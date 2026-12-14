package acme.audit;

/** audit 模块的第 029 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod029 {
    static void register() {
        registry.registerHandler("HK-1126", Mod029::onEvent1);
        registry.registerHandler("HK-1179", Mod029::onEvent2);
        registry.registerHandler("HK-1232", Mod029::onEvent3);
        registry.registerHandler("HK-1285", Mod029::onEvent4);
        registry.registerHandler("HK-1338", Mod029::onEvent5);
        registry.registerHandler("HK-1391", Mod029::onEvent6);
        registry.registerHandler("HK-1444", Mod029::onEvent7);
        registry.registerHandler("HK-1497", Mod029::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("audit", "Mod029", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("audit", "Mod029", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("audit", "Mod029", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("audit", "Mod029", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("audit", "Mod029", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("audit", "Mod029", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("audit", "Mod029", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("audit", "Mod029", event);
    }

}
