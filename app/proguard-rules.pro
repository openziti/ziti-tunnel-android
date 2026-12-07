# Keep line numbers so a crash trace can be retraced with the mapping file, and hide the source file names.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Keep the app class and member names so log tags, thread names and method names in traces stay readable.
-keepnames class org.openziti.mobile.** { *; }
