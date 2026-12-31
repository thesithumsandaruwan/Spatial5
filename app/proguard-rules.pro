# ML Kit and CameraX ship their own consumer rules.

# Keep custom views instantiated from XML layouts.
-keep class dev.spatial5.ui.HeadSceneView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
}
-keep class dev.spatial5.ui.SegmentedControl {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
}
