package android.content;

import android.content.res.AssetManager;

import java.io.File;

/** Minimal stand-in so OfflineStore can run on a desktop JVM. */
public class Context {

    public static final int MODE_PRIVATE = 0;

    private final File filesDir;

    public Context(File filesDir) {
        this.filesDir = filesDir;
    }

    public Context getApplicationContext() {
        return this;
    }

    public File getFilesDir() {
        return filesDir;
    }

    public AssetManager getAssets() {
        return new AssetManager();
    }

    public SharedPreferences getSharedPreferences(String name, int mode) {
        return new SharedPreferences();
    }
}
