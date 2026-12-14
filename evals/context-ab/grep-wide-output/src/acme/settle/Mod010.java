package acme.settle;

/** settle 模块的第 010 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod010 {
    static void register() {
        registry.registerHandler("HK-0423", Mod010::onEvent1);
        registry.registerHandler("HK-0476", Mod010::onEvent2);
        registry.registerHandler("HK-0529", Mod010::onEvent3);
        registry.registerHandler("HK-0582", Mod010::onEvent4);
        registry.registerHandler("HK-0635", Mod010::onEvent5);
        registry.registerHandler("HK-0688", Mod010::onEvent6);
        registry.registerHandler("HK-0741", Mod010::onEvent7);
        registry.registerHandler("HK-0794", Mod010::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("settle", "Mod010", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("settle", "Mod010", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("settle", "Mod010", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("settle", "Mod010", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("settle", "Mod010", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("settle", "Mod010", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("settle", "Mod010", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("settle", "Mod010", event);
    }

}
