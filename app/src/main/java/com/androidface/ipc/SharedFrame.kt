package com.androidface.ipc

import android.os.Build
import android.os.Bundle
import android.os.SharedMemory
import android.system.OsConstants
import androidx.annotation.RequiresApi
import java.nio.ByteBuffer

internal interface FrameRegion : AutoCloseable {
    val bytes: ByteBuffer
    fun handoff(): Bundle
}

@RequiresApi(Build.VERSION_CODES.O_MR1)
internal object SharedFrame {
    private const val KEY = "i420"

    fun create(size: Int): FrameRegion {
        val memory = SharedMemory.create("AndroidFace-I420", size)
        try {
            val bytes = memory.mapReadWrite()
            try {
                check(memory.setProtect(OsConstants.PROT_READ))
                return Region(memory, bytes)
            } catch (failure: Exception) {
                SharedMemory.unmap(bytes)
                throw failure
            }
        } catch (failure: Exception) {
            memory.close()
            throw failure
        }
    }

    fun receive(bundle: Bundle, expectedSize: Int): FrameRegion {
        bundle.classLoader = SharedMemory::class.java.classLoader
        @Suppress("DEPRECATION")
        val memory = requireNotNull(bundle.getParcelable<SharedMemory>(KEY))
        require(memory.size == expectedSize) { "Shared I420 buffer has incorrect capacity" }
        return Region(memory, memory.mapReadOnly())
    }

    fun discard(bundle: Bundle) {
        bundle.classLoader = SharedMemory::class.java.classLoader
        @Suppress("DEPRECATION")
        bundle.getParcelable<SharedMemory>(KEY)?.close()
    }

    private class Region(
        private val memory: SharedMemory,
        override val bytes: ByteBuffer
    ) : FrameRegion {
        override fun handoff() = Bundle().apply { putParcelable(KEY, memory) }

        override fun close() {
            SharedMemory.unmap(bytes)
            memory.close()
        }
    }
}
