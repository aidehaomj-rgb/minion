package acme.order;

/** order 模块的第 002 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod002 {
    static void register() {
        registry.registerHandler("HK-0127", Mod002::onEvent1);
        registry.registerHandler("HK-0180", Mod002::onEvent2);
        registry.registerHandler("HK-0233", Mod002::onEvent3);
        registry.registerHandler("HK-0286", Mod002::onEvent4);
        registry.registerHandler("HK-0339", Mod002::onEvent5);
        registry.registerHandler("HK-0392", Mod002::onEvent6);
        registry.registerHandler("HK-0445", Mod002::onEvent7);
        registry.registerHandler("HK-0498", Mod002::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("order", "Mod002", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("order", "Mod002", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("order", "Mod002", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("order", "Mod002", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("order", "Mod002", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("order", "Mod002", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("order", "Mod002", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("order", "Mod002", event);
    }

}
