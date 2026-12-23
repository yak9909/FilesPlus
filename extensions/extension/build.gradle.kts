extension {
    name = "extensions/extension.mpe"
}

android {
    namespace = "app.filesplus.extension"
}

dependencies {
    // SMB2/3 client (NTLM only). Kerberos/GSS classes are never loaded on Android.
    implementation(libs.smbj)
    implementation(libs.bcprov)
    // Java side of libVLC; its native libraries travel in the patch bundle (patches/build.gradle.kts).
    implementation(libs.libvlc) { isTransitive = false }
}
