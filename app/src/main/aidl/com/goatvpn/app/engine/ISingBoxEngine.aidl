package com.goatvpn.app.engine;

interface ISingBoxEngine {
    void start(String configJson, ISingBoxVpnHost host);
    boolean stop();
    boolean isRunning();
    String engineVersion();
    long[] trafficStats();
}
