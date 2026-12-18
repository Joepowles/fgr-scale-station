"""Takes the alert extension out of project.yml, for a build made before Apple
grants Local Push Connectivity (the app-push-provider entitlement): the App
Store profiles can't carry it until then, and the upload is refused.

The app keeps the weight and camera; FalconLocalPush false tells it so.
Run from mobile/ios before xcodegen; the build machine's copy only."""
import yaml

with open("project.yml") as f:
    project = yaml.safe_load(f)

targets = project["targets"]
del targets["PushProvider"]
app = targets["FalconScale"]
app.pop("dependencies", None)
app["info"]["properties"]["FalconLocalPush"] = False
app["entitlements"]["properties"].pop("com.apple.developer.networking.networkextension", None)

with open("project.yml", "w") as f:
    yaml.safe_dump(project, f, sort_keys=False)
print("Built without the alert extension (Local Push Connectivity not granted yet)")
