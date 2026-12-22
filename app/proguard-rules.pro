# Maximize obfuscation and class/package compression while keeping reflection and JNI targets intact.
-repackageclasses
-allowaccessmodification

# Generic signatures and enclosing metadata required by Gson for List<T>, Map<K, V>, etc.
-keepattributes Signature,InnerClasses,EnclosingMethod

# WebView JS bridge in RecaptchaMinter.
-keepattributes JavascriptInterface
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class dev.stride.reader.RecaptchaMinter$Bridge {
    @android.webkit.JavascriptInterface *;
}

# Native JNI bindings in vpncore (libvpncore_lwip.so binds Java_com_vpncore_lwip_LwipNative_*).
-keep class com.vpncore.lwip.LwipNative { *; }

# Keep fields and constructors of classes serialized/deserialized via Gson without @SerializedName.
-keep class dev.stride.reader.FeedCache$Snapshot { <fields>; <init>(...); }
-keep class dev.stride.reader.AthleteStats { <fields>; <init>(...); }
-keep class dev.stride.reader.Workout { <fields>; <init>(...); }
-keep class dev.stride.reader.Metric { <fields>; <init>(...); }
-keep class dev.stride.reader.ActivityStats { <fields>; <init>(...); }
-keep class dev.stride.reader.Photo { <fields>; <init>(...); }
-keep class dev.stride.reader.Comment { <fields>; <init>(...); }
-keep class dev.stride.reader.Person { <fields>; <init>(...); }
-keep class dev.stride.reader.Challenge { <fields>; <init>(...); }
-keep class dev.stride.reader.Position { <fields>; <init>(...); }
-keep class dev.stride.reader.Cursor { <fields>; <init>(...); }
-keep class dev.stride.reader.Award { <fields>; <init>(...); }
-keep class dev.stride.reader.AwardKind { *; }
-keep class dev.stride.reader.Highlight { <fields>; <init>(...); }
-keep class dev.stride.reader.WeekHistory { <fields>; <init>(...); }
-keep class dev.stride.reader.TrainingStat { <fields>; <init>(...); }

-keep class dev.stride.reader.SavedScreens { <fields>; <init>(...); }
-keep class dev.stride.reader.WorkoutTarget { <fields>; <init>(...); }
-keep class dev.stride.reader.ScreenRoute$* { *; }
-keep class dev.stride.reader.SavedLayer { <fields>; <init>(...); }
-keep class dev.stride.reader.SegmentEffort { <fields>; <init>(...); }
-keep class dev.stride.reader.ClubSummary { <fields>; <init>(...); }
-keep class dev.stride.reader.GalleryChallenge { <fields>; <init>(...); }

-keep class dev.stride.reader.MapViewState { <fields>; <init>(...); }
-keep class dev.stride.reader.Camera { <fields>; <init>(...); }
-keep class dev.stride.reader.ExploreMode { *; }
-keep class dev.stride.reader.ExploreSport { *; }

-keep class dev.stride.reader.ResultParser$Response { <fields>; <init>(...); }
-keep class dev.stride.reader.ResultParser$ActivityData { <fields>; <init>(...); }
-keep class dev.stride.reader.ResultParser$Streams { <fields>; <init>(...); }
