package com.androidface.recognition

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock.elapsedRealtimeNanos
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.androidface.detection.EDGE_DIMENSIONS
import com.androidface.detection.FACE_FIELDS
import com.androidface.ipc.DetectionPacket
import com.androidface.ipc.FrameHeader
import com.androidface.ipc.RecognitionPacket
import java.util.ArrayDeque
import java.util.UUID

internal class RecognitionController(context: Context) {
    data class Entry(val id: String, val name: String, val templates: Int, val compatible: Boolean)
    data class Enrollment(val name: String, val selectedId: String?, val samples: Int, val target: Int, val ready: Boolean)
    data class Conflict(val candidates: List<Entry>)
    private data class Draft(
        val name: String, val selectedId: String?, val consentAt: Long, val deadline: Long,
        val samples: MutableList<FloatArray> = mutableListOf(), var track: Long? = null, var ready: Boolean = false
    )
    private data class Sampled(
        val generation: Long, val session: Long, val frame: Long, val epoch: Long, val version: Long,
        val capture: Long, val tracks: LongArray, val faceCount: Int
    )
    private data class Observation(
        val status: String, val candidate: Identity?, val count: Int, val first: Long, val last: Long, val score: Float?
    )

    private val main = Handler(Looper.getMainLooper())
    private val profile = RecognitionProfile.installed(context)
    private val store = RosterStore(context)
    private val history = ArrayDeque<Sampled>()
    private val confirmationNanos = ArrayDeque<Long>()
    private val firstSeen = mutableMapOf<Long, Long>()
    private val measuredTracks = mutableSetOf<Long>()
    private val observations = mutableMapOf<Long, Observation>()
    private var tracks = LongArray(0)
    private var roster: Roster? = null
    private var compatible = emptyList<Identity>()
    private var comparison = emptyList<Identity>()
    private var draft: Draft? = null
    private var cameraActive by mutableStateOf(false)
    private var closed = false
    private var epoch = 0L
    private var frameId = -1L
    private var lastFrameAt = 0L
    private var solutionHealth: String? = null
    private var enrollmentHint = ""

    @Volatile var request = RecognitionRequest(RecognitionRequest.OFF, 0L)
        private set
    var enabled by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    var entries by mutableStateOf(emptyList<Entry>())
        private set
    var enrollment by mutableStateOf<Enrollment?>(null)
        private set
    var conflict by mutableStateOf<Conflict?>(null)
        private set
    var notice by mutableStateOf("")
        private set
    var message by mutableStateOf("正在读取本地名册")
        private set
    var labels by mutableStateOf(emptyList<String?>())
        private set
    var timings by mutableStateOf<Pair<Long, Long>?>(null)
        private set
    var confirmation by mutableStateOf<Pair<Long, Long>?>(null)
        private set
    val evaluation get() = profile?.evaluation == true
    val canEnroll get() = profile != null && cameraActive && roster != null && !saving
    val canIdentify get() = profile != null && roster != null && !saving
    val canRetryRoster get() = roster == null && !saving

    init { load() }

    fun load() {
        if (closed || saving) return
        storage(null) { store.read() }
    }

    fun eraseUnreadable() {
        if (closed || !canRetryRoster) return
        enabled = false
        storage("已移除无法读取的名册") { store.eraseUnreadable() }
    }

    fun toggleIdentification(value: Boolean) {
        if (value && !canIdentify) return
        enabled = value
        solutionHealth = null
        invalidate()
    }

    fun onCamera(active: Boolean) {
        val changed = cameraActive != active
        cameraActive = active
        if (!active) timings = null
        if (!active && draft != null) {
            discardDraft()
            notice = "相机停流，未提交的采集已取消"
        }
        if (changed || !active) invalidate() else refreshMessage()
    }

    fun foregroundEnded() {
        enabled = false
        onCamera(false)
    }

    fun close() {
        closed = true
        foregroundEnded()
        compatible = emptyList()
        comparison = emptyList()
        roster = null
    }

    fun startEnrollment(name: String, selectedId: String?, consent: Boolean): Boolean {
        val policy = profile ?: return false
        val existing = roster ?: return false
        val clean = name.trim()
        if (!canEnroll || draft != null || !consent || clean.isEmpty() || clean.length > 40 || clean.any(Char::isISOControl)) {
            notice = "请使用有效姓名，并由本人明确同意注册"
            return false
        }
        if (selectedId != null && existing.identities.none { it.id == selectedId }) return false
        if (selectedId == null && existing.identities.size >= policy.capacity) {
            notice = "已达到当前名册容量 ${policy.capacity}，请先删除不用的身份"
            return false
        }
        conflict = null
        notice = ""
        enrollmentHint = "请本人单独面向镜头"
        draft = Draft(clean, selectedId, System.currentTimeMillis(), elapsedRealtimeNanos() + ENROLLMENT_TIMEOUT_NS)
        updateEnrollment()
        invalidate()
        return true
    }

    fun cancelEnrollment() {
        discardDraft()
        conflict = null
        notice = "未提交的采集已取消"
        invalidate()
    }

    fun clearConflict() { conflict = null }

    fun confirmEnrollment() {
        val batch = draft?.takeIf { it.ready } ?: return
        val policy = profile ?: return
        val snapshot = roster ?: return
        if (saving || !cameraActive || elapsedRealtimeNanos() >= batch.deadline) {
            cancelEnrollment()
            return
        }
        val center = Biometrics.center(batch.samples) ?: return cancelEnrollment()
        val scores = (batch.samples + listOf(center)).flatMap { Biometrics.rank(it, compatible) }
            .groupBy { it.identity.id }.mapValues { (_, ranks) -> ranks.maxOf { it.score } }
        val rivals = compatible.filter { it.id != batch.selectedId &&
            (scores[it.id] ?: -2f) >= policy.duplicateThreshold - policy.matchMargin }
            .sortedByDescending { scores[it.id] }
        val duplicates = rivals.firstOrNull()?.let { scores.getValue(it.id) >= policy.duplicateThreshold } == true
        val selected = compatible.firstOrNull { it.id == batch.selectedId }
        val selectedFloor = selected?.let { identity ->
            batch.samples.minOf { sample -> identity.templates.maxOf { Biometrics.dot(sample, it) } }
        }
        if (duplicates || (rivals.size >= 2 &&
                scores.getValue(rivals[0].id) - scores.getValue(rivals[1].id) <= policy.matchMargin) ||
            (selected != null && selectedFloor!! < policy.enrollmentConsistency)) {
            conflict = Conflict(rivals.map(::entry))
            notice = if (duplicates || rivals.size >= 2) "发现跨身份重复或相近候选，未保存；请核对身份后重新采集"
                else "采集内容与所选身份不一致，未保存；请重新采集"
            discardDraft()
            invalidate()
            return
        }
        val templates = batch.samples.map(FloatArray::copyOf)
        val identity = Identity(batch.selectedId ?: UUID.randomUUID().toString(), batch.name,
            RecognitionProfile.CONSENT_VERSION, batch.consentAt, maxOf(batch.consentAt, System.currentTimeMillis()),
            policy.space, templates)
        val replacement = snapshot.identities.filterNot { it.id == identity.id } + identity
        discardDraft()
        storage("已保存 ${identity.name}") { store.replace(snapshot.revision, replacement) }
    }

    fun remove(identityId: String, template: Int?, withdraw: Boolean) {
        val snapshot = roster ?: return
        val identity = snapshot.identities.firstOrNull { it.id == identityId } ?: return
        if (saving || (template != null && template !in identity.templates.indices)) return
        val next = if (template == null) emptyList() else identity.templates.filterIndexed { index, _ -> index != template }
        val replacement = snapshot.identities.mapNotNull {
            if (it.id != identityId) it else if (next.isEmpty()) null
            else it.copy(templates = next, updatedAt = maxOf(it.updatedAt, System.currentTimeMillis()))
        }
        discardDraft()
        conflict = null
        storage(if (withdraw) "已撤回同意并删除身份模板" else "已删除选定模板") {
            store.replace(snapshot.revision, replacement)
        }
    }

    fun onDetection(frame: FrameHeader, packet: DetectionPacket, now: Long) {
        if (!cameraActive || frame.recognitionEpoch != epoch || request.mode == RecognitionRequest.OFF) return
        val count = packet.faces.size / FACE_FIELDS
        frameId = frame.frameId
        lastFrameAt = frame.analyzerEntryNs
        tracks = packet.faceTracks ?: LongArray(0)
        val live = tracks.filter { it != 0L }.toSet()
        observations.keys.retainAll(live)
        firstSeen.keys.retainAll(live)
        measuredTracks.retainAll(live)
        live.forEach { if (it !in measuredTracks) firstSeen.putIfAbsent(it, lastFrameAt) }
        if (request.mode == RecognitionRequest.ENROLL) {
            if (count != 1 || live.size != 1) {
                resetSamples(if (count == 0) "未检测到人脸" else "请只保留一张清晰的人脸")
            } else if (draft?.track?.let { it !in live } == true) {
                resetSamples("人脸连续性已中断，正在重新采集")
            }
        }
        if (packet.recognitionSampled) {
            history.addLast(Sampled(frame.generation, frame.cameraSessionId, frame.frameId, frame.recognitionEpoch,
                roster?.revision ?: -1, lastFrameAt, tracks, count))
            while (history.size > 12) history.removeFirst()
        }
        render(now)
    }

    fun onRecognition(packet: RecognitionPacket, now: Long) {
        val policy = profile ?: return
        if (!cameraActive || packet.recognitionEpoch != epoch || request.mode == RecognitionRequest.OFF) return
        val sample = history.firstOrNull { it.generation == packet.generation && it.session == packet.cameraSessionId &&
            it.frame == packet.frameId && it.epoch == epoch && it.version == roster?.revision } ?: return
        history.remove(sample)
        if (now - sample.capture !in 0 until policy.labelAgeNs) return
        timings = packet.cropNs to packet.runNs
        solutionHealth = when (packet.status) {
            RecognitionStatus.OK -> null
            RecognitionStatus.THERMAL -> "设备过热，已暂停识别"
            else -> "识别服务不可用，检测仍可用"
        }
        if (solutionHealth != null) {
            observations.clear()
            resetSamples(requireNotNull(solutionHealth))
            render(now)
            return
        }
        val indices = packet.faceIndices ?: return
        val evaluated = packet.evaluatedIndices ?: return
        val raw = packet.embeddings ?: return
        if (evaluated.size > policy.faceLimit || indices.size > evaluated.size || raw.size != indices.size * EDGE_DIMENSIONS ||
            evaluated.distinct().size != evaluated.size || evaluated.any { it !in 0 until sample.faceCount } ||
            indices.distinct().size != indices.size || indices.any { it !in evaluated }) return
        val live = tracks.filter { it != 0L }.toSet()
        val embeddings = indices.asIterable().mapIndexedNotNull { index, face ->
            val track = sample.tracks.getOrNull(face)?.takeIf { it in live } ?: return@mapIndexedNotNull null
            val start = index * EDGE_DIMENSIONS
            Biometrics.normalized(raw.copyOfRange(start, start + EDGE_DIMENSIONS))?.let { track to it }
        }.toMap()
        if (request.mode == RecognitionRequest.ENROLL) collect(sample, embeddings) else {
            evaluated.asIterable().mapNotNull { sample.tracks.getOrNull(it)?.takeIf { track -> track in live } }.forEach { track ->
                val previous = observations[track]
                if (previous != null && previous.last >= sample.capture) return@forEach
                val embedding = embeddings[track]
                val match = embedding?.let { Biometrics.match(it, comparison, policy) }
                val candidate = match?.identity
                val continuing = previous?.takeIf { candidate != null && it.candidate?.id == candidate.id &&
                    (it.count >= policy.confirmationFrames || sample.capture - it.first <= policy.confirmationWindowNs) &&
                    sample.capture - it.last < policy.labelAgeNs }
                val status = when { embedding == null -> "质量不足"; candidate == null -> "未知"; else -> "确认中" }
                val count = ((continuing?.count ?: 0) + 1).coerceAtMost(policy.confirmationFrames)
                observations[track] = Observation(status, candidate, count,
                    continuing?.first ?: sample.capture, sample.capture, match?.score)
            }
            val candidates = observations.values.mapNotNull { it.candidate?.id }.groupingBy { it }.eachCount()
            for ((track, observation) in observations) {
                if (observation.count == policy.confirmationFrames && candidates[observation.candidate?.id] == 1) {
                    val started = firstSeen.remove(track) ?: continue
                    measuredTracks.add(track)
                    recordConfirmation(now - started)
                }
            }
        }
        render(now)
    }

    private fun collect(sample: Sampled, embeddings: Map<Long, FloatArray>) {
        val batch = draft ?: return
        val params = profile ?: return
        val track = sample.tracks.singleOrNull() ?: return
        if (sample.faceCount != 1 || track == 0L || tracks.singleOrNull() != track) return
        val embedding = embeddings[track]
        if (embedding == null) {
            resetSamples("质量不足，请调整光线并正对相机")
            return
        }
        if (batch.track != track || batch.samples.any { Biometrics.dot(it, embedding) < params.enrollmentConsistency }) {
            resetSamples("检测到身份变化，已重新采集")
        }
        batch.track = track
        batch.samples.add(embedding)
        enrollmentHint = "正在采集，请缓慢改变角度"
        if (batch.samples.size == params.enrollmentSamples) {
            batch.ready = true
            enrollmentHint = "采集完成，请由本人确认保存"
            updateEnrollment()
            invalidate()
        } else updateEnrollment()
    }

    fun tick(now: Long) {
        if (draft?.let { now >= it.deadline } == true) {
            discardDraft()
            notice = "注册超时，未提交的采集已取消"
            invalidate()
        }
        if (lastFrameAt != 0L && now - lastFrameAt > 600_000_000L) {
            observations.clear()
            firstSeen.clear()
            measuredTracks.clear()
            tracks = LongArray(0)
            history.clear()
            lastFrameAt = 0L
            resetSamples("等待新相机帧，已清除未完成样本")
        }
        render(now)
    }

    fun labelsFor(frame: Long): List<String?> = if (frame == frameId) labels else emptyList()

    private fun render(now: Long) {
        val policy = profile
        if (policy == null || request.mode != RecognitionRequest.IDENTIFY || !cameraActive) {
            labels = emptyList()
        } else {
            observations.entries.removeAll { now - it.value.last >= policy.labelAgeNs }
            val duplicateIds = observations.values.mapNotNull { it.candidate?.id }.groupingBy { it }.eachCount()
            labels = tracks.map { track ->
                val health = solutionHealth
                val observation = observations[track]
                val candidate = observation?.candidate
                when {
                    health != null -> health
                    track == 0L -> "重新确认"
                    observation == null -> "分析中"
                    candidate == null -> observation.status
                    duplicateIds[candidate.id] != 1 -> "重新确认"
                    observation.count < policy.confirmationFrames -> "确认中"
                    else -> candidate.name
                }
            }
        }
        refreshMessage()
    }

    private fun resetSamples(hint: String) {
        val batch = draft?.takeUnless { it.ready } ?: return
        batch.samples.forEach { it.fill(0f) }
        batch.samples.clear()
        batch.track = null
        enrollmentHint = hint
        updateEnrollment()
    }

    private fun discardDraft() {
        draft?.samples?.forEach { it.fill(0f) }
        draft = null
        updateEnrollment()
    }

    private fun updateEnrollment() {
        enrollment = draft?.let { Enrollment(it.name, it.selectedId, it.samples.size,
            requireNotNull(profile).enrollmentSamples, it.ready) }
        refreshMessage()
    }

    private fun storage(success: String?, action: () -> Roster) {
        saving = true
        notice = ""
        invalidate()
        RosterStore.io.execute {
            val outcome = runCatching(action)
            val current = outcome.getOrNull() ?: runCatching { store.read() }.getOrNull()
            main.post {
                if (closed) return@post
                roster = current
                compatible = current?.identities?.filter(::compatible).orEmpty()
                comparison = if (profile?.multiTemplate != false) compatible else compatible.mapNotNull { identity ->
                    Biometrics.center(identity.templates)?.let { identity.copy(templates = listOf(it)) }
                }
                entries = current?.identities?.map(::entry)?.sortedWith(compareBy<Entry> { it.name }.thenBy { it.id }).orEmpty()
                saving = false
                notice = if (outcome.isSuccess) success.orEmpty() else if (current == null)
                    "本地名册不可用，未启用身份匹配；可重试读取" else "操作未确认，已重新读取持久名册，请核对后重试"
                invalidate()
            }
        }
    }

    private fun compatible(identity: Identity) = identity.space == profile?.space &&
        identity.consentVersion == RecognitionProfile.CONSENT_VERSION

    private fun entry(identity: Identity) = Entry(identity.id, identity.name, identity.templates.size, compatible(identity))

    private fun invalidate() {
        history.clear()
        observations.clear()
        firstSeen.clear()
        measuredTracks.clear()
        tracks = LongArray(0)
        labels = emptyList()
        frameId = -1
        lastFrameAt = 0
        request = RecognitionRequest(when {
            !cameraActive || saving || roster == null || profile == null -> RecognitionRequest.OFF
            draft?.ready == false -> RecognitionRequest.ENROLL
            draft != null -> RecognitionRequest.OFF
            enabled && compatible.isNotEmpty() -> RecognitionRequest.IDENTIFY
            else -> RecognitionRequest.OFF
        }, ++epoch)
        refreshMessage()
    }

    private fun refreshMessage() {
        message = when {
            saving -> "正在处理本地名册"
            profile == null -> "未安装符合此构建要求的识别工件或参数"
            roster == null -> "本地名册不可用"
            draft != null -> enrollmentHint
            !enabled -> "身份识别未开启"
            !cameraActive -> "等候前置相机和 AI 服务"
            compatible.isEmpty() -> if (entries.isEmpty()) "名册为空，请先注册" else "没有兼容模板，请重录"
            solutionHealth != null -> requireNotNull(solutionHealth)
            else -> "EdgeFace-XXS 本地识别已开启"
        }
    }

    private fun recordConfirmation(nanos: Long) {
        confirmationNanos.addLast(nanos)
        if (confirmationNanos.size > 96) confirmationNanos.removeFirst()
        val sorted = confirmationNanos.sorted()
        confirmation = sorted[(sorted.size - 1) / 2] to sorted[(sorted.size * 95 - 1) / 100]
    }

    private companion object { const val ENROLLMENT_TIMEOUT_NS = 60_000_000_000L }
}
