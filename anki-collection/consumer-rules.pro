# The engine's native code calls these by name.
-keep class net.ankiweb.rsdroid.NativeMethods { *; }

# protobuf-lite reads its message fields by name.
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite { <fields>; }

# The engine logs through slf4j, which works without a logger.
-dontwarn org.slf4j.impl.StaticLoggerBinder
