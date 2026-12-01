package com.alonmeller.xrlite;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;

/** Desktop harness: runs the Android app's Bridge on a normal JVM (for testing). */
public final class TestMain {
  public static void main(String[] args) throws Exception {
    final File web = new File(args.length > 0 ? args[0] : "desktop/public");
    final File cfg = new File(args.length > 1 ? args[1] : "/tmp/xrlite-test-config.json");
    Bridge b = new Bridge(new Bridge.Platform() {
      public InputStream openAsset(String path) throws IOException { return new FileInputStream(new File(web, path.substring(4))); }
      public String loadConfig() { try { return new String(Files.readAllBytes(cfg.toPath()), "UTF-8"); } catch (IOException e) { return null; } }
      public void saveConfig(String json) { try { Files.write(cfg.toPath(), json.getBytes("UTF-8")); } catch (IOException ignored) { } }
      public void log(String msg) { System.out.println(msg); }
    });
    b.start();
    Thread.currentThread().join();
  }
}
