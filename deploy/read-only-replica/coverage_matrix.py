from assets import exercise
from matrix import matrix, recipes
from packages import run

verified = matrix() | exercise() | run()
assert verified == set(recipes), (set(recipes) - verified, verified - set(recipes))
print("Verified payloads for all", len(verified), "repository recipes")
