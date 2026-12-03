package com.androidface.ipc;

parcelable LivenessPacket {
    long generation;
    long cameraSessionId;
    long frameId;
    boolean failed;
    int[] faceIndices;
    float[] risks;
}
