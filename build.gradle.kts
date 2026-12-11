plugins {
    id("com.android.application") version "9.5.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.21" apply false
}

// On macOS, ~/Documents syncs to iCloud Drive, which can drop duplicate files into build folders
// and break R8. Keep build output in ~/Library/Caches on macOS, and standard build/ on Linux/CI.
if (System.getProperty("os.name").lowercase().contains("mac")) {
    allprojects {
        layout.buildDirectory.set(file("${System.getProperty("user.home")}/Library/Caches/rexAndroid/${project.name}"))
    }
}
