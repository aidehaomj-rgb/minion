package acme.notify;

/** notify 模块的第 021 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod021 {
    static void register() {
        registry.registerHandler("HK-0830", Mod021::onEvent1);
        registry.registerHandler("HK-0883", Mod021::onEvent2);
        registry.registerHandler("HK-0936", Mod021::onEvent3);
        registry.registerHandler("HK-0989", Mod021::onEvent4);
        registry.registerHandler("HK-1042", Mod021::onEvent5);
        registry.registerHandler("HK-1095", Mod021::onEvent6);
        registry.registerHandler("HK-1148", Mod021::onEvent7);
        registry.registerHandler("HK-1201", Mod021::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("notify", "Mod021", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("notify", "Mod021", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("notify", "Mod021", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("notify", "Mod021", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("notify", "Mod021", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("notify", "Mod021", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("notify", "Mod021", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("notify", "Mod021", event);
    }

}
