import json
import unittest
from sandbox_plan import review


def resource(kind, **values):
    return {"mode": "managed", "type": "aws_" + kind,
            "change": {"actions": ["create"], "after": {"id": "fixture", **values}}}


def plan():
    dbs = [resource("db_instance", db_name=db, engine="postgres", multi_az=False,
                    storage_encrypted=True, publicly_accessible=False, manage_master_user_password=True,
                    deletion_protection=True, backup_retention_period=14, password="DO_NOT_PRINT")
           for db in ("orders", "releases")]
    return {"variables": {"environment": {"value": "sandbox"}, "capacity_profile": {"value": "student"}},
            "resource_changes": [resource("eks_cluster"), resource("vpc"), resource("nat_gateway"), *dbs]}


class SandboxPlanTest(unittest.TestCase):
    def test_minimal_report(self):
        result = review(plan())
        self.assertTrue(result["profile_checks_passed"])
        self.assertNotIn("DO_NOT_PRINT", json.dumps(result))

    def test_reject_changes(self):
        for mutation in (lambda p: p["resource_changes"].pop(),
                         lambda p: p["variables"]["environment"].update(value="production"),
                         lambda p: p["resource_changes"][0]["change"].update(actions=["delete", "create"]),
                         lambda p: p["resource_changes"][-1]["change"].update(after_unknown={"publicly_accessible": True}),
                         lambda p: p["resource_changes"][-1]["change"]["after"].update(storage_encrypted=False)):
            obj = plan()
            mutation(obj)
            self.assertFalse(review(obj)["profile_checks_passed"])


if __name__ == "__main__":
    unittest.main()
