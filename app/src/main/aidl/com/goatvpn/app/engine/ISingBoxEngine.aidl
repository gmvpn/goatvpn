package com.goatvpn.app.engine;

import com.goatvpn.app.engine.ISingBoxVpnHost;

interface ISingBoxEngine {
    void start(String configJson, ISingBoxVpnHost host);
    boolean stop();
    boolean isRunning();
    String engineVersion();
    long[] trafficStats();
}
