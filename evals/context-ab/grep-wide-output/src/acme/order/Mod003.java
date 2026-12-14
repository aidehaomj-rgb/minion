package acme.order;

/** order 模块的第 003 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod003 {
    static void register() {
        registry.registerHandler("HK-0164", Mod003::onEvent1);
        registry.registerHandler("HK-0217", Mod003::onEvent2);
        registry.registerHandler("HK-0270", Mod003::onEvent3);
        registry.registerHandler("HK-0323", Mod003::onEvent4);
        registry.registerHandler("HK-0376", Mod003::onEvent5);
        registry.registerHandler("HK-0429", Mod003::onEvent6);
        registry.registerHandler("HK-0482", Mod003::onEvent7);
        registry.registerHandler("HK-0535", Mod003::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("order", "Mod003", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("order", "Mod003", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("order", "Mod003", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("order", "Mod003", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("order", "Mod003", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("order", "Mod003", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("order", "Mod003", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("order", "Mod003", event);
    }

}
