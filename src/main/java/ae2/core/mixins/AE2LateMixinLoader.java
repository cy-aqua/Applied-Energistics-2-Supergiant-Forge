package ae2.core.mixins;

public final class AE2LateMixinLoader implements zone.rong.mixinbooter.ILateMixinLoader {
    @Override
    public java.util.List<String> getMixinConfigs() {
        return java.util.List.of("ae2.mod.mixins.json");
    }
}
