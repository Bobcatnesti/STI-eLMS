package android.content;

/** Minimal stand-in: the check sets the cache limit it wants to exercise. */
public class SharedPreferences {

    /** Cache limit in MB handed to OfflineStore. */
    public static int cacheLimitMb = 500;

    public int getInt(String key, int fallback) {
        return "cache_limit_mb".equals(key) ? cacheLimitMb : fallback;
    }
}
