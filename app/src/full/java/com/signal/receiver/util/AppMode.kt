package com.signal.receiver.util

/**
 * Compile-time marker for the "full" (owner) build flavor.
 *
 * The owner's phone runs this variant: full receiver features plus the
 * in-app Sender, History and Settings screens. See app/build.gradle.kts
 * productFlavors for how the two variants are produced from one codebase.
 */
object AppMode {
    const val KID = false
    const val APP_TYPE = "full"
}
