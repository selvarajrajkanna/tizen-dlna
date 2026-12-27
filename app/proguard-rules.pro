-keepattributes SourceFile,LineNumberTable
-dontobfuscate

-keep class org.tizendlna.app.fs.NativeDirScanner {
    private static native byte[] nativeListDir(byte[]);
    private static native byte[] nativeBuildTree(byte[]);
    private static native byte[] nativeProbeMedia(byte[]);
}
