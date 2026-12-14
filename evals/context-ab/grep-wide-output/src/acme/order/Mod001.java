package acme.order;

/** order 模块的第 001 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod001 {
    static void register() {
        registry.registerHandler("HK-0090", Mod001::onEvent1);
        registry.registerHandler("HK-0143", Mod001::onEvent2);
        registry.registerHandler("HK-0196", Mod001::onEvent3);
        registry.registerHandler("HK-0249", Mod001::onEvent4);
        registry.registerHandler("HK-0302", Mod001::onEvent5);
        registry.registerHandler("HK-0355", Mod001::onEvent6);
        registry.registerHandler("HK-0408", Mod001::onEvent7);
        registry.registerHandler("HK-0461", Mod001::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("order", "Mod001", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("order", "Mod001", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("order", "Mod001", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("order", "Mod001", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("order", "Mod001", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("order", "Mod001", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("order", "Mod001", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("order", "Mod001", event);
    }

}
