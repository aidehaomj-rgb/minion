package acme.audit;

/** audit 模块的第 026 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod026 {
    static void register() {
        registry.registerHandler("HK-1015", Mod026::onEvent1);
        registry.registerHandler("HK-1068", Mod026::onEvent2);
        registry.registerHandler("HK-1121", Mod026::onEvent3);
        registry.registerHandler("HK-1174", Mod026::onEvent4);
        registry.registerHandler("HK-1227", Mod026::onEvent5);
        registry.registerHandler("HK-1280", Mod026::onEvent6);
        registry.registerHandler("HK-1333", Mod026::onEvent7);
        registry.registerHandler("HK-1386", Mod026::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("audit", "Mod026", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("audit", "Mod026", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("audit", "Mod026", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("audit", "Mod026", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("audit", "Mod026", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("audit", "Mod026", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("audit", "Mod026", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("audit", "Mod026", event);
    }

}
