package acme.risk;

/** risk 模块的第 019 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod019 {
    static void register() {
        registry.registerHandler("HK-0756", Mod019::onEvent1);
        registry.registerHandler("HK-0809", Mod019::onEvent2);
        registry.registerHandler("HK-0862", Mod019::onEvent3);
        registry.registerHandler("HK-0915", Mod019::onEvent4);
        registry.registerHandler("HK-0968", Mod019::onEvent5);
        registry.registerHandler("HK-1021", Mod019::onEvent6);
        registry.registerHandler("HK-1074", Mod019::onEvent7);
        registry.registerHandler("HK-1127", Mod019::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("risk", "Mod019", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("risk", "Mod019", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("risk", "Mod019", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("risk", "Mod019", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("risk", "Mod019", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("risk", "Mod019", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("risk", "Mod019", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("risk", "Mod019", event);
    }

}
