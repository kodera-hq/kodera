# The release packaging check reads these named constants directly from APK DEX.
-keep class io.kodera.android.BuildConfig {
    public static final boolean DEBUG;
    public static final java.lang.String APPLICATION_ID;
    public static final java.lang.String BUILD_TYPE;
    public static final java.lang.String KODERA_CORE_ORIGIN;
    public static final java.lang.String KODERA_ISSUER_ORIGINS;
    public static final java.lang.String KODERA_CLIENT_ID;
    public static final java.lang.String KODERA_CONSOLE_ORIGIN;
}

# Gson uses these backing field names as keys in sealed sign-out records.
# Preserve the keys so pending records from earlier releases can still be read.
-keep,allowobfuscation class io.kodera.android.client.SignOutIntent
-keepclassmembers class io.kodera.android.client.SignOutIntent {
    private final <fields>;
}

# Preserve Gson @SerializedName annotations and sealed push cleanup / state DTO fields under R8.
-keepattributes RuntimeVisibleAnnotations,Signature
-keep,allowobfuscation class io.kodera.android.client.PendingPushCleanup
-keepclassmembers class io.kodera.android.client.PendingPushCleanup {
    <fields>;
}
-keep,allowobfuscation class io.kodera.android.push.PersistedPushState
-keepclassmembers class io.kodera.android.push.PersistedPushState {
    <fields>;
}
-keep,allowobfuscation class io.kodera.android.push.PushRoomRouteHint
-keepclassmembers class io.kodera.android.push.PushRoomRouteHint {
    <fields>;
}
