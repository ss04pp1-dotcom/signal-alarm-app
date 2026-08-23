import os

repo_path = "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt"
if os.path.exists(repo_path):
    with open(repo_path, "r") as f:
        repo = f.read()

    # When registering device, make sure we use currentUser uid if ownerUid is missing
    # wait, the error is PERMISSION_DENIED. Which means the Firestore rule is blocking it.
    # Where are the firestore rules defined?
    # Actually, is the user even signed in anonymously when registering?
    pass

