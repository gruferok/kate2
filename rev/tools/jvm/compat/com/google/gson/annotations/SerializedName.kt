package com.google.gson.annotations

/**
 * Stand-in for gson's `@SerializedName`, used by `TrackObject` and friends.
 *
 * Retention and targets mirror gson 2.8.5 exactly (`FIELD`, `METHOD`): that matters,
 * because with no `PARAMETER` target Kotlin places the annotation on the *backing
 * field* of a constructor property — which is where the binder looks for it. Adding
 * `VALUE_PARAMETER` here would silently move it and break name mapping.
 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FIELD, AnnotationTarget.PROPERTY_GETTER)
annotation class SerializedName(val value: String, val alternate: Array<String> = [])
