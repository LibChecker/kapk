# One reflective entry point. No application rules or service resource merging required.
-keep,allowoptimization class io.github.libchecker.kapk.libdeflate.ProviderV1 {
    public <init>();
}
# RegisterNatives looks up this exact class and these two methods.
-keep,allowoptimization class io.github.libchecker.kapk.libdeflate.NativeBridge {
    public static native int protocol();
    public static native int inflate(byte[],int,byte[],int,java.util.function.BooleanSupplier);
}
