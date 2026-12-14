package acme.report;

/** report 模块的第 012 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod012 {
    static void register() {
        registry.registerHandler("HK-0497", Mod012::onEvent1);
        registry.registerHandler("HK-0550", Mod012::onEvent2);
        registry.registerHandler("HK-0603", Mod012::onEvent3);
        registry.registerHandler("HK-0656", Mod012::onEvent4);
        registry.registerHandler("HK-0709", Mod012::onEvent5);
        registry.registerHandler("HK-0762", Mod012::onEvent6);
        registry.registerHandler("HK-0815", Mod012::onEvent7);
        registry.registerHandler("HK-0868", Mod012::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("report", "Mod012", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("report", "Mod012", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("report", "Mod012", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("report", "Mod012", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("report", "Mod012", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("report", "Mod012", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("report", "Mod012", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("report", "Mod012", event);
    }

}
