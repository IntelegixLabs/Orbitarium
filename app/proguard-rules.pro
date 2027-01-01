# Keep custom ECS systems/components (instantiated reflectively by the Spatial runtime)
-keep class * extends com.pico.spatial.core.ecs.System { public <init>(); }
-keep class * extends com.pico.spatial.core.ecs.Component { *; }
