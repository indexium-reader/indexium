pluginManagement {
	repositories {
		gradlePluginPortal()
		mavenCentral()
		google()
	}
}
dependencyResolutionManagement {
	repositories {
		mavenCentral()
		google()
	}
}
rootProject.name = "indexium-linux"
include("core", "app")
