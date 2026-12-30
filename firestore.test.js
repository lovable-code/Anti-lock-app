import assert from "node:assert/strict";
import fs from "node:fs";
import test from "node:test";
import {
  assertFails,
  assertSucceeds,
  initializeTestEnvironment,
} from "@firebase/rules-unit-testing";

/**
 * SentinelX v2 Firestore Security Rules Test Suite
 *
 * Run against local Firestore emulator:
 *   firebase emulators:start --only firestore
 *   FIRESTORE_EMULATOR_HOST="127.0.0.1:8085" node --test firestore.test.js
 */
test("SentinelX v2 zero-trust Firestore security rules", async () => {
  const rules = fs.readFileSync("firestore.rules", "utf8");
  const testEnv = await initializeTestEnvironment({
    projectId: "sentinelx-mdm-rules-test",
    firestore: {
      rules,
      host: "127.0.0.1",
      port: 8085,
    },
  });

  try {
    await testEnv.withSecurityRulesDisabled(async (ctx) => {
      const db = ctx.firestore();
      await db.doc("users/adminA/devices/dev1").set({
        id: "dev1",
        ownerId: "adminA",
        name: "Pixel 9",
        enrollmentState: "ENROLLED",
      });
      await db.doc("users/adminA/devices/dev2").set({
        id: "dev2",
        ownerId: "adminA",
        name: "Pixel 8",
        enrollmentState: "ENROLLED",
      });
      await db.doc("users/adminA/devices/dev1/commands/cmd1").set({
        commandId: "cmd1",
        ownerId: "adminA",
        deviceId: "dev1",
        commandType: "LOCK_DEVICE",
        status: "AUTHORIZED",
        signature: "sig",
      });
      await db.doc("users/adminA/devices/dev1/auditLogs/log1").set({
        id: "log1",
        message: "Enrolled",
        level: "INFO",
      });
      await db.doc("enrollmentTokens/hash123").set({
        tokenHash: "hash123",
        ownerId: "adminA",
        used: false,
      });
    });

    const unauth = testEnv.unauthenticatedContext().firestore();
    const adminA = testEnv.authenticatedContext("adminA", { role: "ADMIN" }).firestore();
    const adminB = testEnv.authenticatedContext("adminB", { role: "ADMIN" }).firestore();
    const viewerA = testEnv.authenticatedContext("adminA", { role: "VIEWER" }).firestore();
    const device1 = testEnv
      .authenticatedContext("device_uid_1", { role: "DEVICE", ownerId: "adminA", deviceId: "dev1" })
      .firestore();

    // Unauthenticated denied everywhere
    await assertFails(unauth.doc("users/adminA/devices/dev1").get());
    await assertFails(unauth.doc("enrollmentTokens/hash123").get());

    // Admin A reads own device & audit log, cannot create/sign commands or delete audit logs
    await assertSucceeds(adminA.doc("users/adminA/devices/dev1").get());
    await assertSucceeds(adminA.doc("users/adminA/devices/dev1/auditLogs/log1").get());
    await assertFails(adminA.doc("users/adminA/devices/dev1/commands/cmd2").set({ commandType: "LOCK_DEVICE" }));
    await assertFails(adminA.doc("users/adminA/devices/dev1/auditLogs/log1").delete());
    await assertFails(adminA.doc("users/adminA/devices/dev1").update({ smsSecret: "leak" }));
    await assertFails(adminA.doc("enrollmentTokens/hash123").get());

    // Cross-tenant admin B denied
    await assertFails(adminB.doc("users/adminA/devices/dev1").get());
    await assertFails(adminB.doc("users/adminA/devices/dev1/commands/cmd1").get());

    // Viewer cannot mutate device metadata
    await assertSucceeds(viewerA.doc("users/adminA/devices/dev1").get());
    await assertFails(viewerA.doc("users/adminA/devices/dev1").update({ name: "Hijacked" }));

    // Device 1 can read self & ack own command, update own telemetry ONLY
    await assertSucceeds(device1.doc("users/adminA/devices/dev1").get());
    await assertSucceeds(device1.doc("users/adminA/devices/dev1").update({ batteryPercentage: 77 }));
    await assertSucceeds(device1.doc("users/adminA/devices/dev1/commands/cmd1").update({ status: "RECEIVED" }));

    // Device 1 CANNOT access Device 2, tamper command signature, inject secrets, or delete logs
    await assertFails(device1.doc("users/adminA/devices/dev2").get());
    await assertFails(device1.doc("users/adminA/devices/dev1").update({ enrollmentState: "ENROLLED", ownerId: "evil" }));
    await assertFails(device1.doc("users/adminA/devices/dev1").update({ pin: "1234" }));
    await assertFails(device1.doc("users/adminA/devices/dev1/commands/cmd1").update({ status: "SUCCEEDED", signature: "forged" }));
    await assertFails(device1.doc("users/adminA/devices/dev1/auditLogs/log1").delete());

    // Free Spark Plan direct-owner account (NO custom `role` claim)
    const sparkOwnerA = testEnv.authenticatedContext("sparkA", {}).firestore();
    const sparkOwnerB = testEnv.authenticatedContext("sparkB", {}).firestore();

    await assertSucceeds(
      sparkOwnerA.doc("users/sparkA/devices/phone1").set({
        id: "phone1",
        ownerId: "sparkA",
        name: "My Phone",
        batteryPercentage: 80,
      })
    );
    await assertFails(
      sparkOwnerA.doc("users/sparkA/devices/phone2").set({
        id: "phone2",
        ownerId: "sparkA",
        smsSecret: "forbidden",
      })
    );
    await assertSucceeds(
      sparkOwnerA.doc("users/sparkA/pairing/ABCD1234").set({
        code: "ABCD1234",
        ownerId: "sparkA",
        used: false,
      })
    );
    await assertSucceeds(
      sparkOwnerA.doc("users/sparkA/devices/phone1/commands/scmd1").set({
        commandId: "scmd1",
        ownerId: "sparkA",
        deviceId: "phone1",
        commandType: "LOCK_DEVICE",
        payloadJson: "{}",
        status: "PENDING",
        issuedAt: 1000,
        expiresAt: 999999,
      })
    );
    await assertFails(
      sparkOwnerA.doc("users/sparkA/devices/phone1/commands/scmdBad").set({
        commandId: "scmdBad",
        ownerId: "sparkA",
        deviceId: "phone1",
        commandType: "DROP_ALL",
        payloadJson: "{}",
        status: "PENDING",
        issuedAt: 1000,
        expiresAt: 999999,
      })
    );
    await assertSucceeds(
      sparkOwnerA.doc("users/sparkA/devices/phone1/commands/scmd1").update({
        status: "SUCCEEDED",
        executedAt: 2000,
        errorMessage: "",
      })
    );
    // Cross-user Spark access MUST fail
    await assertFails(sparkOwnerB.doc("users/sparkA/devices/phone1").get());
    await assertFails(sparkOwnerB.doc("users/sparkA/devices/phone1/commands/scmd1").get());
    await assertFails(sparkOwnerA.doc("users/adminA/devices/dev1").get());
  } finally {
    await testEnv.cleanup();
  }
});
