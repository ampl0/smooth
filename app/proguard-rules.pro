# Framework-instantiated components are created by the system, not by app code;
# keep them (and their constructors) explicit for R8.
-keep class app.smooth.MainActivity { *; }
-keep class app.smooth.CompressService { *; }
-keep class app.smooth.SmoothProvider { *; }
