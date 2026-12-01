package com.alonmeller.xrlite;

import java.io.File;
import java.io.FileOutputStream;
import java.util.HashMap;
import java.util.Map;

/** Offline test of RecCore: 18 channels of tones -> 18 mono WAVs + stereo mix. */
public final class RecTest {
  public static void main(String[] a) throws Exception {
    final Map<String, Object> s = new HashMap<String, Object>();
    s.put("/ch/01/mix/fader", 0.75f); s.put("/ch/01/mix/pan", 0f);      // ch1 hard left, 0 dB
    s.put("/ch/02/mix/fader", 0.75f); s.put("/ch/02/mix/pan", 1f);      // ch2 hard right
    s.put("/ch/03/mix/on", 0);                                          // ch3 muted
    for (int c = 4; c <= 16; c++) s.put("/ch/" + (c < 10 ? "0" : "") + c + "/mix/fader", 0f); // others down
    s.put("/rtn/aux/mix/fader", 0f);
    RecCore.MixState ms = new RecCore.MixState() {
      public float getFloat(String k, float d) { Object o = s.get(k); return o instanceof Number ? ((Number) o).floatValue() : d; }
      public int getInt(String k, int d) { Object o = s.get(k); return o instanceof Number ? ((Number) o).intValue() : d; }
    };
    File dir = new File(a[0]); dir.mkdirs();
    int n = 18, rate = 48000;
    RecCore.WavFile[] t = new RecCore.WavFile[n];
    for (int c = 0; c < n; c++) t[c] = new RecCore.WavFile(new FileOutputStream(new File(dir, String.format("%02d.wav", c + 1))), 1, rate);
    RecCore.WavFile mix = new RecCore.WavFile(new FileOutputStream(new File(dir, "00 MIX.wav")), 2, rate);
    RecCore core = new RecCore(ms, n, t, mix);
    int frames = 4800; float[] buf = new float[frames * n]; long pos = 0;
    for (int blk = 0; blk < 20; blk++) {           // 2 seconds
      for (int j = 0; j < frames; j++, pos++)
        for (int c = 0; c < n; c++) buf[j * n + c] = (float) (0.5 * Math.sin(2 * Math.PI * (220 * (c + 1)) * pos / rate));
      core.process(buf, frames);
    }
    core.close();
    System.out.println("ok");
  }
}
