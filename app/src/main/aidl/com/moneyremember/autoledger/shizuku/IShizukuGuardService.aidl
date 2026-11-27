package com.moneyremember.autoledger.shizuku;

interface IShizukuGuardService {
    void destroy() = 16777114;
    void exit() = 1;
    String applyKeepAliveAndGrantPermissions(String packageName, String a11yComponent, String notifComponent) = 2;
    boolean startDaemonWatchdog(String packageName, String a11yComponent, String notifComponent, String guardServiceComponent, int intervalSec) = 3;
    void stopDaemonWatchdog() = 4;
    boolean isDaemonWatchdogRunning() = 5;
    int getServerUid() = 6;
}
