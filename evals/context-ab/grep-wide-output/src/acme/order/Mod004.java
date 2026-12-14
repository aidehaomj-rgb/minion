package acme.order;

/** order 模块的第 004 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod004 {
    static void register() {
        registry.registerHandler("HK-0201", Mod004::onEvent1);
        registry.registerHandler("HK-0254", Mod004::onEvent2);
        registry.registerHandler("HK-0307", Mod004::onEvent3);
        registry.registerHandler("HK-0360", Mod004::onEvent4);
        registry.registerHandler("HK-0413", Mod004::onEvent5);
        registry.registerHandler("HK-0466", Mod004::onEvent6);
        registry.registerHandler("HK-0519", Mod004::onEvent7);
        registry.registerHandler("HK-0572", Mod004::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("order", "Mod004", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("order", "Mod004", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("order", "Mod004", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("order", "Mod004", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("order", "Mod004", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("order", "Mod004", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("order", "Mod004", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("order", "Mod004", event);
    }

}
