package nz.mega.sdk;

/**
 * mega-client: the key the SDK's databases are encrypted with (see
 * patches/encrypt-databases.patch). In the SDK's package because SWIG's MegaApi class, which has
 * the native call, isn't public.
 */
public final class DatabaseKey {
    private DatabaseKey() {
    }

    /**
     * Databases opened from now on are encrypted with [key]; null or empty turns that off. Call
     * it before signing in, with the same key every time for the same session.
     */
    public static void set(String key) {
        MegaApi.setDatabaseKey(key);
    }
}
