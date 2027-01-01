# WorkManager stores the worker's class name with every enqueued request, so a renamed ack worker makes work enqueued
# by the previous app version unrunnable. WorkManager's own rules (work-runtime 2.8.1) keep only public
# ListenableWorker subclasses and Worker subclasses; this covers the rest, e.g. one built by the app's WorkerFactory.
-keepnames class * extends androidx.work.ListenableWorker
