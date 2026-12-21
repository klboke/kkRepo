from assets import exercise
from matrix import matrix, recipes
from packages import run

verified = matrix() | exercise() | run()
assert verified == set(recipes), (set(recipes) - verified, verified - set(recipes))
formats = {r.rsplit("-", 1)[0] for r in verified}
print("Verified payloads for all", len(verified), "repository recipes,", len(formats), "formats")
