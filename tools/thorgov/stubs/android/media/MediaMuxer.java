package android.media;
public class MediaMuxer { public MediaMuxer(String p, int fmt) throws java.io.IOException {} public int addTrack(MediaFormat f) { return 0; } public void start() {} public void stop() {} public void release() {}
  public void writeSampleData(int t, java.nio.ByteBuffer b, MediaCodec.BufferInfo i) {} }
