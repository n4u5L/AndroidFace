package com.androidface.ipc;

import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import com.androidface.ipc.FrameHeader;
import com.androidface.ipc.IDetectionCallback;

interface IDetectionService {
    void connect(long generation, IDetectionCallback callback);
    oneway void submitFrame(in FrameHeader frame, in Bundle newSharedBuffer);
    @nullable ParcelFileDescriptor submitPipeFrame(in FrameHeader frame);
    oneway void disconnect(long generation);
}
