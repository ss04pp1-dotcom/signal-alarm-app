import os

repo_path = "app/src/main/java/com/signal/receiver/firebase/FcmTokenRegistrar.kt"
with open(repo_path, "r") as f:
    repo = f.read()

repo = repo.replace("settingsStore.setFcmRegistered(true)", "settingsStore.setFcmRegistered(true)\n            settingsStore.setFcmError(\"\")")
repo = repo.replace("return@runCatching token // at least the local token is cached; retry later", "settingsStore.setFcmError(it.message ?: \"Unknown error\")\n                return@runCatching token")

repo = repo.replace("val t = fcm.token.await()", "val t = fcm.token.await()")
repo = repo.replace("suspend fun ensureRegistered(force: Boolean = false): Result<String> = runCatching {", "suspend fun ensureRegistered(force: Boolean = false): Result<String> = runCatching {\n        try {")
repo = repo.replace("token\n    }", "token\n        } catch (e: Exception) {\n            settingsStore.setFcmError(e.message ?: e.toString())\n            throw e\n        }\n    }")

with open(repo_path, "w") as f:
    f.write(repo)
print("Updated FcmTokenRegistrar.kt")
