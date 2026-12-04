package com.androidface.ipc;

parcelable DetectionPacket {
    long generation;
    long cameraSessionId;
    long frameId;
    int status;
    String detail;
    int inputHeight;
    int inputWidth;
    int threads;
    int backend;
    boolean calibrating;
    long serviceReceivedNs;
    long preprocessStartNs;
    long preprocessNs;
    long runNs;
    long decodeNs;
    long resultNs;
    int thermalStatus;
    boolean recognitionSampled;
    long[] faceTracks;
    float[] faces;
}
