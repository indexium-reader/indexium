plugins {
	kotlin("jvm") version "2.4.20" apply false
	kotlin("plugin.compose") version "2.4.20" apply false
	id("org.jetbrains.compose") version "1.13.0" apply false
}

// MuPDF is built from source at a pinned version. The script does nothing when that is already done.
tasks.register<Exec>("buildMupdf") {
	inputs.files("native/build-mupdf.sh", "native/undo.patch")
	outputs.files("native/out/libmupdf.jar", "native/out/libmupdf_java64.so")
	commandLine("bash", "native/build-mupdf.sh")
}
