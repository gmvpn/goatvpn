package com.goatvpn.app.engine;

import android.os.ParcelFileDescriptor;

interface ISingBoxVpnHost {
    ParcelFileDescriptor duplicateTunFd();
    boolean protectSocket(in ParcelFileDescriptor socket);
    void recordEngineLog(String level, String message);
}
