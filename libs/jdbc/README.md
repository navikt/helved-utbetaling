# Migrations

`Migrator().migrate()` discovers SQL resources directly under `migrations/` on
the classpath, including inside JARs. Package scripts as ordinary resources;
no generated index, extraction, or Docker migration copy is needed.

```kotlin
Migrator().migrate()
Migrator(classpath = "custom/migrations").migrate()
Migrator(File("/custom/migrations")).migrate()
Migrator(listOf(File("first"), File("second"))).migrate()
```

Run migrations with the datasource coroutine context, as before. Discovery
includes dependency JARs. Use an application-specific prefix if dependencies
also publish migrations. Duplicate versions and empty classpath locations fail
clearly. Explicit filesystem directories may be empty.

`JdbcConfig.migrations` defaults to an empty list, selecting classpath
`migrations/`. A non-empty list overrides discovery with filesystem directories.

In this repository, Gradle packages each module's `migrations/` directory under
classpath `migrations/`, and split-JAR packaging keeps it in `app.jar`. Other
build systems only need to package the same ordinary resource layout.
