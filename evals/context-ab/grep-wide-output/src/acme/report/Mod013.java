package acme.report;

/** report 模块的第 013 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod013 {
    static void register() {
        registry.registerHandler("HK-0534", Mod013::onEvent1);
        registry.registerHandler("HK-0587", Mod013::onEvent2);
        registry.registerHandler("HK-0640", Mod013::onEvent3);
        registry.registerHandler("HK-0693", Mod013::onEvent4);
        registry.registerHandler("HK-0746", Mod013::onEvent5);
        registry.registerHandler("HK-0799", Mod013::onEvent6);
        registry.registerHandler("HK-0852", Mod013::onEvent7);
        registry.registerHandler("HK-0905", Mod013::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("report", "Mod013", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("report", "Mod013", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("report", "Mod013", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("report", "Mod013", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("report", "Mod013", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("report", "Mod013", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("report", "Mod013", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("report", "Mod013", event);
    }

}
