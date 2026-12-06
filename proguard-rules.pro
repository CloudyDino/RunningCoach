# Release-build ProGuard rules, added to Compose Desktop's defaults.

# Enum.valueOf (and Kotlin's Enum.valueOf / enumValues) find an enum's constants through its static values() method by
# reflection. ProGuard drops values() when no code calls it directly, and the release app then fails with
# "<enum> is not an enum class". Keep both methods on every enum.
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
