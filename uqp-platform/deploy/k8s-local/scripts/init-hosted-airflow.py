"""Create a local, tenant-scoped snapshot reader token without exposing it to the terminal."""
import argparse
import hashlib
import json
import re
import secrets
import subprocess


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--tenant", required=True)
    parser.add_argument("--client-id", required=True)
    args = parser.parse_args()
    for field in (args.tenant, args.client_id):
        if not re.fullmatch(r"[a-zA-Z0-9_.-]{1,128}", field):
            parser.error("Invalid tenant or service principal client id")
    token = secrets.token_urlsafe(48)
    credentials = [{"tenant": args.tenant, "servicePrincipalClientId": args.client_id,
                    "tokenSha256": hashlib.sha256(token.encode("ascii")).hexdigest()}]
    resource = {"apiVersion": "v1", "kind": "Secret",
                "metadata": {"name": "uqp-airflow3-hosted", "namespace": "uqp"},
                "stringData": {"token": token, "credentials": json.dumps(credentials)}}
    # create, not apply. Never replace an existing runner binding or store last-applied credentials.
    result = subprocess.run(["kubectl", "--context", "docker-desktop", "-n", "uqp", "create", "-f", "-"],
                            input=json.dumps(resource).encode("utf-8"), capture_output=True)
    if result.returncode:
        raise SystemExit("Could not create the local hosted reader. Check context and existing Secret.")
    print("Created uqp-airflow3-hosted for the local scheduler.")


if __name__ == "__main__":
    main()
