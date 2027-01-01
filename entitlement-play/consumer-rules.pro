# WorkManager stores the worker's class name with every enqueued request, and the app passes its ack worker to
# PlayBilling.create(). A renamed worker makes work enqueued by the previous app version unrunnable. WorkManager's own
# rules (work-runtime 2.8.1) keep only public ListenableWorker subclasses and Worker subclasses.
-keepnames class * extends androidx.work.ListenableWorker
