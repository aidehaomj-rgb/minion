package acme.audit;

/** audit 模块的第 028 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod028 {
    static void register() {
        registry.registerHandler("HK-1089", Mod028::onEvent1);
        registry.registerHandler("HK-1142", Mod028::onEvent2);
        registry.registerHandler("HK-1195", Mod028::onEvent3);
        registry.registerHandler("HK-1248", Mod028::onEvent4);
        registry.registerHandler("HK-1301", Mod028::onEvent5);
        registry.registerHandler("HK-1354", Mod028::onEvent6);
        registry.registerHandler("HK-1407", Mod028::onEvent7);
        registry.registerHandler("HK-1460", Mod028::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("audit", "Mod028", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("audit", "Mod028", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("audit", "Mod028", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("audit", "Mod028", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("audit", "Mod028", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("audit", "Mod028", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("audit", "Mod028", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("audit", "Mod028", event);
    }

}
