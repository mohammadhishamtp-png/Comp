# Keep Gemini/Retrofit model classes (Gson reflection)
-keep class com.adhdcompanion.focus.data.remote.** { *; }
-keep class com.adhdcompanion.focus.model.** { *; }

# Keep Android system-instantiated services & receivers
-keep class * extends android.accessibilityservice.AccessibilityService
-keep class * extends android.service.notification.NotificationListenerService
-keep class com.adhdcompanion.focus.blocker.** { *; }

# Keep Room entities & DAOs
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class * { *; }

# Keep Firebase, Credential Manager & Coroutines metadata
-keepattributes Signature
-keepattributes *Annotation*
-keepattributes InnerClasses
-keepattributes EnclosingMethod
-keep class com.google.firebase.** { *; }
-keep class com.google.android.libraries.identity.googleid.** { *; }
-keep class androidx.credentials.** { *; }

# Keep Jarvis autonomous agent & ActionRouter models
-keep class com.adhdcompanion.focus.jarvis.** { *; }
-keep class com.adhdcompanion.focus.data.ai.ActionRouter { *; }
-keep class com.adhdcompanion.focus.data.ai.JarvisActionCommand { *; }
-keep class com.adhdcompanion.focus.data.ai.JarvisActionParams { *; }
-keep class com.adhdcompanion.focus.data.ai.JarvisActionType { *; }

# Keep TensorFlow Lite, ML Kit Face Detection & CameraX
-keep class org.tensorflow.lite.** { *; }
-keep class com.google.mlkit.** { *; }
-keep class androidx.camera.** { *; }

-dontwarn okhttp3.**
-dontwarn retrofit2.**
-dontwarn kotlinx.coroutines.**
-dontwarn org.tensorflow.lite.**
