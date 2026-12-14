package acme.report;

/** report 模块的第 015 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod015 {
    static void register() {
        registry.registerHandler("HK-0608", Mod015::onEvent1);
        registry.registerHandler("HK-0661", Mod015::onEvent2);
        registry.registerHandler("HK-0714", Mod015::onEvent3);
        registry.registerHandler("HK-0767", Mod015::onEvent4);
        registry.registerHandler("HK-0820", Mod015::onEvent5);
        registry.registerHandler("HK-0873", Mod015::onEvent6);
        registry.registerHandler("HK-0926", Mod015::onEvent7);
        registry.registerHandler("HK-0979", Mod015::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("report", "Mod015", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("report", "Mod015", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("report", "Mod015", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("report", "Mod015", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("report", "Mod015", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("report", "Mod015", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("report", "Mod015", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("report", "Mod015", event);
    }

}
