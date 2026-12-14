package acme.settle;

/** settle 模块的第 008 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod008 {
    static void register() {
        registry.registerHandler("HK-0349", Mod008::onEvent1);
        registry.registerHandler("HK-0402", Mod008::onEvent2);
        registry.registerHandler("HK-0455", Mod008::onEvent3);
        registry.registerHandler("HK-0508", Mod008::onEvent4);
        registry.registerHandler("HK-0561", Mod008::onEvent5);
        registry.registerHandler("HK-0614", Mod008::onEvent6);
        registry.registerHandler("HK-0667", Mod008::onEvent7);
        registry.registerHandler("HK-0720", Mod008::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("settle", "Mod008", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("settle", "Mod008", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("settle", "Mod008", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("settle", "Mod008", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("settle", "Mod008", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("settle", "Mod008", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("settle", "Mod008", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("settle", "Mod008", event);
    }

}
