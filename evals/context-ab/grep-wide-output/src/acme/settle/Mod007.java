package acme.settle;

/** settle 模块的第 007 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod007 {
    static void register() {
        registry.registerHandler("HK-0312", Mod007::onEvent1);
        registry.registerHandler("HK-0365", Mod007::onEvent2);
        registry.registerHandler("HK-0418", Mod007::onEvent3);
        registry.registerHandler("HK-0471", Mod007::onEvent4);
        registry.registerHandler("HK-0524", Mod007::onEvent5);
        registry.registerHandler("HK-0577", Mod007::onEvent6);
        registry.registerHandler("HK-0630", Mod007::onEvent7);
        registry.registerHandler("HK-0683", Mod007::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("settle", "Mod007", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("settle", "Mod007", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("settle", "Mod007", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("settle", "Mod007", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("settle", "Mod007", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("settle", "Mod007", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("settle", "Mod007", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("settle", "Mod007", event);
    }

}
