# The native library finds these classes and methods by name (FindClass, RegisterNatives and
# GetMethodID in tunnel.cpp and keychain.cpp). Shrinking would drop the ones Kotlin never calls:
# JNI_OnLoad fails if a registered native is gone, and a callback is only called from C++.

-keep class org.openziti.tunnel.Tunnel {
    native <methods>;
    void addRoute(java.lang.String);
    void delRoute(java.lang.String);
    void commitRoutes();
    void onEvent(java.lang.String);
    void onResponse(java.lang.String, java.util.concurrent.CompletableFuture);
}

-keep class org.openziti.tunnel.Keychain {
    java.security.KeyStore$PrivateKeyEntry loadKey(java.lang.String);
    int keyType(java.security.KeyStore$PrivateKeyEntry);
    byte[] pubKey(java.security.KeyStore$PrivateKeyEntry);
    byte[] sign(java.security.KeyStore$PrivateKeyEntry, java.nio.ByteBuffer);
    java.security.KeyStore$PrivateKeyEntry genKey(java.lang.String, java.lang.String);
    void deleteKey(java.lang.String);
}
