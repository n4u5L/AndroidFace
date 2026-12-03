package com.androidface.ipc;

import com.androidface.ipc.DetectionPacket;
import com.androidface.ipc.LivenessPacket;
import com.androidface.ipc.RecognitionPacket;

interface IDetectionCallback {
    void onFaces(long generation, long cameraSessionId, long frameId, in float[] faces);
    oneway void onComplete(in DetectionPacket result);
    oneway void onRecognition(in RecognitionPacket result);
    oneway void onLiveness(in LivenessPacket result);
}
