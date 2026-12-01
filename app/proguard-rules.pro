# LuaJ finds its libraries and coerces Java values by reflection: keep it whole.
-keep class org.luaj.** { *; }
-dontwarn org.luaj.**
# LuaJ's JSE parts reference desktop-only classes (javax.script, BCEL, ...)
-dontwarn javax.script.**
-dontwarn org.apache.bcel.**
