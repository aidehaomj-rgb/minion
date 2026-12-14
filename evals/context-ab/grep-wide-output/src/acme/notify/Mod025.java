package acme.notify;

/** notify 模块的第 025 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod025 {
    static void register() {
        registry.registerHandler("HK-0978", Mod025::onEvent1);
        registry.registerHandler("HK-1031", Mod025::onEvent2);
        registry.registerHandler("HK-1084", Mod025::onEvent3);
        registry.registerHandler("HK-1137", Mod025::onEvent4);
        registry.registerHandler("HK-1190", Mod025::onEvent5);
        registry.registerHandler("HK-1243", Mod025::onEvent6);
        registry.registerHandler("HK-1296", Mod025::onEvent7);
        registry.registerHandler("HK-1349", Mod025::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("notify", "Mod025", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("notify", "Mod025", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("notify", "Mod025", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("notify", "Mod025", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("notify", "Mod025", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("notify", "Mod025", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("notify", "Mod025", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("notify", "Mod025", event);
    }

}
