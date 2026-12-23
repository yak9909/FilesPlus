group = "app.filesplus"

patches {
    about {
        name = "yak9909 Files Patches"
        description = "Patches for Files by Google: custom skip duration, folder tab actions, move queue, SMB, high-res playback"
        source = "git@github.com:yak9909/FilesPlus.git"
        author = "yak9909"
        contact = "na"
        website = "na"
        license = "GPLv3"
    }
}

// Separate configuration so gson is available at runtime for the
// generatePatchesList task but never bundled into the APK.
val patchListGeneratorClasspath = configurations.create("patchListGeneratorClasspath")

// libVLC's native libraries, taken from the same artifact as the extension's classes.
// The app is 32-bit; -PvlcAbis=armeabi-v7a,x86_64 adds the emulator's ABI for testing.
val vlcArtifact = configurations.create("vlcArtifact") { isTransitive = false }
val vlcAbis = providers.gradleProperty("vlcAbis").orElse("armeabi-v7a").map { it.split(',') }

val vlcLibraries = tasks.register<Sync>("vlcLibraries") {
    val abis = vlcAbis.get()
    inputs.property("abis", abis)
    from(provider { zipTree(vlcArtifact.singleFile) }) {
        abis.forEach { include("jni/$it/*.so") }
        eachFile { path = path.replaceFirst("jni/", "vlc/lib/") }
        includeEmptyDirs = false
    }
    into(layout.buildDirectory.dir("vlcLibraries"))
}
sourceSets["main"].resources.srcDir(vlcLibraries)

dependencies {
    "vlcArtifact"(variantOf(libs.libvlc) { artifactType("aar") })
    compileOnly(libs.gson)
    patchListGeneratorClasspath(libs.gson)
}

tasks {
    register<JavaExec>("generatePatchesList") {
        description = "Build patch with patch list"

        dependsOn(build)

        classpath = sourceSets["main"].runtimeClasspath + patchListGeneratorClasspath
        mainClass.set("util.PatchListGeneratorKt")
    }

    // Used by gradle-semantic-release-plugin.
    publish {
        dependsOn("generatePatchesList")
    }
}
