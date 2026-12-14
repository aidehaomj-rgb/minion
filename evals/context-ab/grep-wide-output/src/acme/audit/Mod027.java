package acme.audit;

/** audit 模块的第 027 号登记类（示例素材）。八个处理函数都登记到注册表 */
public final class Mod027 {
    static void register() {
        registry.registerHandler("HK-1052", Mod027::onEvent1);
        registry.registerHandler("HK-1105", Mod027::onEvent2);
        registry.registerHandler("HK-1158", Mod027::onEvent3);
        registry.registerHandler("HK-1211", Mod027::onEvent4);
        registry.registerHandler("HK-1264", Mod027::onEvent5);
        registry.registerHandler("HK-1317", Mod027::onEvent6);
        registry.registerHandler("HK-1370", Mod027::onEvent7);
        registry.registerHandler("HK-1423", Mod027::onEvent8);
    }

    static void onEvent1(Object event) {
        Ledger.record("audit", "Mod027", event);
    }

    static void onEvent2(Object event) {
        Ledger.record("audit", "Mod027", event);
    }

    static void onEvent3(Object event) {
        Ledger.record("audit", "Mod027", event);
    }

    static void onEvent4(Object event) {
        Ledger.record("audit", "Mod027", event);
    }

    static void onEvent5(Object event) {
        Ledger.record("audit", "Mod027", event);
    }

    static void onEvent6(Object event) {
        Ledger.record("audit", "Mod027", event);
    }

    static void onEvent7(Object event) {
        Ledger.record("audit", "Mod027", event);
    }

    static void onEvent8(Object event) {
        Ledger.record("audit", "Mod027", event);
    }

}
