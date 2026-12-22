package android.content.res;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Minimal stand-in: serves the repo's assets from the directory named by the
 * {@code elms.assets.dir} system property (set by run.ps1), like AssetManager
 * serves them from the APK.
 */
public class AssetManager {

    public InputStream open(String fileName) throws IOException {
        String dir = System.getProperty("elms.assets.dir", "assets");
        return new FileInputStream(new File(dir, fileName));
    }
}
