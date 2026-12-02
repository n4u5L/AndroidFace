package com.androidface.ipc;

parcelable RecognitionPacket {
    long generation;
    long cameraSessionId;
    long frameId;
    long recognitionEpoch;
    int status;
    int[] evaluatedIndices;
    int[] faceIndices;
    float[] embeddings;
    long cropNs;
    long runNs;
}
