"""
Example WSGI entry point for PythonAnywhere Web tab.
Copy the contents into /var/www/<yourusername>_pythonanywhere_com_wsgi.py
and configure environment variables (never commit real service account keys).
"""

import os
import sys

PROJECT_DIR = "/home/YOUR_USERNAME/makadon_relay"
if PROJECT_DIR not in sys.path:
    sys.path.insert(0, PROJECT_DIR)

# Set these via PythonAnywhere Web tab / virtualenv postactivate (never hardcode keys):
os.environ.setdefault("FIREBASE_PROJECT_ID", "gen-lang-client-0537330491")
os.environ.setdefault(
    "FIRESTORE_DATABASE_ID",
    "ai-studio-android-makadonm-e0e81af2-2a23-408d-8cd8-0cae9fefa2f6",
)
# Path to private service account JSON stored outside any public/git directory (chmod 600):
os.environ.setdefault("FIREBASE_SERVICE_ACCOUNT_PATH", "/home/YOUR_USERNAME/private/firebase-sa.json")
os.environ.setdefault("ALLOWED_ORIGINS", "")

from app import app as application  # noqa: E402,F401
