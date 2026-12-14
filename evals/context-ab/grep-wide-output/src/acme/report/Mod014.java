package acme.report;

/** report 模块的第 014 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod014 {
    static void register() {
        registry.registerHandler("HK-0571", Mod014::onEvent1);
        registry.registerHandler("HK-0624", Mod014::onEvent2);
        registry.registerHandler("HK-0677", Mod014::onEvent3);
        registry.registerHandler("HK-0730", Mod014::onEvent4);
        registry.registerHandler("HK-0783", Mod014::onEvent5);
        registry.registerHandler("HK-0836", Mod014::onEvent6);
        registry.registerHandler("HK-0889", Mod014::onEvent7);
        registry.registerHandler("HK-0942", Mod014::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("report", "Mod014", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("report", "Mod014", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("report", "Mod014", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("report", "Mod014", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("report", "Mod014", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("report", "Mod014", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("report", "Mod014", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("report", "Mod014", event);
    }

}
