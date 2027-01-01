# El motor lo arranca app_process por su nombre.
-keep class app.wtm.engine.Main { public static void main(java.lang.String[]); }
-dontobfuscate
-keep class com.flyfishxu.kadb.** { *; }
-keep class org.conscrypt.** { *; }
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
-dontwarn **
