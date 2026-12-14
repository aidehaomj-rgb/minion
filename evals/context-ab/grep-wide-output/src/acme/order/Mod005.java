package acme.order;

/** order 模块的第 005 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod005 {
    static void register() {
        registry.registerHandler("HK-0238", Mod005::onEvent1);
        registry.registerHandler("HK-0291", Mod005::onEvent2);
        registry.registerHandler("HK-0344", Mod005::onEvent3);
        registry.registerHandler("HK-0397", Mod005::onEvent4);
        registry.registerHandler("HK-0450", Mod005::onEvent5);
        registry.registerHandler("HK-0503", Mod005::onEvent6);
        registry.registerHandler("HK-0556", Mod005::onEvent7);
        registry.registerHandler("HK-0609", Mod005::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("order", "Mod005", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("order", "Mod005", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("order", "Mod005", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("order", "Mod005", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("order", "Mod005", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("order", "Mod005", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("order", "Mod005", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("order", "Mod005", event);
    }

}
