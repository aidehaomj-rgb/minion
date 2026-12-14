package acme.audit;

/** audit 模块的第 030 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod030 {
    static void register() {
        registry.registerHandler("HK-1163", Mod030::onEvent1);
        registry.registerHandler("HK-1216", Mod030::onEvent2);
        registry.registerHandler("HK-1269", Mod030::onEvent3);
        registry.registerHandler("HK-1322", Mod030::onEvent4);
        registry.registerHandler("HK-1375", Mod030::onEvent5);
        registry.registerHandler("HK-1428", Mod030::onEvent6);
        registry.registerHandler("HK-1481", Mod030::onEvent7);
        registry.registerHandler("HK-1534", Mod030::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("audit", "Mod030", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("audit", "Mod030", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("audit", "Mod030", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("audit", "Mod030", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("audit", "Mod030", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("audit", "Mod030", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("audit", "Mod030", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("audit", "Mod030", event);
    }

}
