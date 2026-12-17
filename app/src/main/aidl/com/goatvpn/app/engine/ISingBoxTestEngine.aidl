package com.goatvpn.app.engine;

import com.goatvpn.app.engine.ISingBoxVpnHost;

interface ISingBoxTestEngine {
    void startTest(String configJson, ISingBoxVpnHost host);
    boolean stopTest();
    boolean isTestRunning();
    String engineVersion();
}
