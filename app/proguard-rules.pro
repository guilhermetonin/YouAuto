# YouAuto R8/ProGuard rules (used when building release with -PenableR8=true).
# Preserve line numbers for readable crash reports without exposing local source paths.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Keep Android Auto, Media, Provider, NotificationListener, and Activity entry points.
-keep public class io.github.guilhermetonin.youauto.YoutubeCarAppService
-keep public class io.github.guilhermetonin.youauto.MediaService
-keep public class io.github.guilhermetonin.youauto.ThumbProvider
-keep public class io.github.guilhermetonin.youauto.NavListener
-keep public class io.github.guilhermetonin.youauto.LoginActivity
-keep public class io.github.guilhermetonin.youauto.SettingsActivity
-keep public class io.github.guilhermetonin.youauto.ShareActivity

# Keep Car App Library reflective models and templates.
-keep class androidx.car.app.** { *; }
-dontwarn androidx.car.app.**

# Keep WebViewCompat / WebMessageListener APIs intact.
-keep class androidx.webkit.** { *; }
-keep class org.chromium.support_lib_boundary.** { *; }
