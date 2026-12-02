package com.androidface.ipc;

parcelable FrameHeader {
    long generation;
    long cameraSessionId;
    long frameId;
    long cameraTimestampNs;
    boolean cameraTimestampRealtime;
    long analyzerEntryNs;
    long copyFinishedNs;
    int width;
    int height;
    int cropLeft;
    int cropTop;
    int cropRight;
    int cropBottom;
    int rotation;
    int dataSpace;
    int inputHeight;
    int inputWidth;
    int threads;
    int backend;
    float scoreThreshold;
    float nmsThreshold;
    int calibrationEpoch;
    int recognitionMode;
    long recognitionEpoch;
    String cameraId;
    float[] sensorToBuffer;
}
