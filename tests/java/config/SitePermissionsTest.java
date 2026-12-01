package config;

public final class SitePermissionsTest {
    public static void main(String[] args) {
        String origin = "https://Example.COM:443";
        require(SitePermissions.normalizeOrigin(origin).equals("https://example.com"), "origin normalization");
        SitePermissions.clearAll();
        require(SitePermissions.get(origin) == SitePermissions.Decision.ASK, "default is not ask");
        SitePermissions.set(origin, true);
        require(SitePermissions.get(origin) == SitePermissions.Decision.ALLOW, "allow not stored");
        SitePermissions.set(origin, false);
        require(SitePermissions.get(origin) == SitePermissions.Decision.DENY, "deny not stored");
        require(SitePermissions.all().containsKey("https://example.com"), "manager missing origin");
        SitePermissions.clear(origin);
        require(SitePermissions.get(origin) == SitePermissions.Decision.ASK, "clear did not restore ask");
        SitePermissions.set(origin, true);
        SitePermissions.clearAll();
        require(SitePermissions.get(origin) == SitePermissions.Decision.ASK, "clearAll failed");
        System.out.println("Site permission persistence passed: ask/allow/deny/clear/manager");
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
