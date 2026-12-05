const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_123";
const BOB_UID = "bob_456";

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function validSalePayload(uid, invoiceNumber = "INV-001") {
  return {
    id: 1,
    invoiceNumber,
    customerName: "Rahim Textiles",
    customerPhone: "01700000000",
    itemsSummary: "Cotton Sharee x 2",
    itemsCount: 2,
    subtotal: 1300,
    discount: 100,
    totalAmount: 1200,
    paidAmount: 1000,
    dueAmount: 200,
    paymentMethod: "CASH",
    note: "Delivered",
    timestamp: 1765000000000,
    createdAtFormatted: "2026-12-03 10:00:00",
    syncedAt: 1765000001000,
    updatedAt: new Date(Date.now() - 1000),
    userId: uid,
  };
}

function validFinancePayload(uid, type = "EXPENSE") {
  return {
    id: 10,
    type,
    title: "Fabric Purchase",
    amount: 3500,
    category: "Raw Materials",
    monthYear: "December 2026",
    note: "Wholesale batch",
    timestamp: 1765000000000,
    createdAtFormatted: "2026-12-03 10:00:00",
    syncedAt: 1765000001000,
    updatedAt: new Date(Date.now() - 1000),
    userId: uid,
  };
}

function validSelfTrainPayload(uid, title = "Shop Rules") {
  return {
    id: 1,
    title,
    content: "All Eid Sharee discounts are 10% for VIP customers.",
    isActive: true,
    timestamp: 1765000000000,
    syncedAt: 1765000001000,
    updatedAt: new Date(Date.now() - 1000),
    userId: uid,
  };
}

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

// --- Unauthenticated Access Tests ---
test("Unauthenticated user: cannot read sales_records or monthly_finances", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("sales_records").where("userId", "==", ALICE_UID).get());
  await assertFails(unauthDb.collection("monthly_finances").where("userId", "==", ALICE_UID).get());
});

test("Unauthenticated user: cannot create sale record or finance record", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("sales_records").doc("INV-001").set(validSalePayload(ALICE_UID)));
  await assertFails(unauthDb.collection("monthly_finances").doc("FIN_EXPENSE_10").set(validFinancePayload(ALICE_UID)));
});

// --- Unknown Collection Catch-All Deny ---
test("Authenticated user: cannot access undeclared collections", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertFails(aliceDb.collection("admins").doc(ALICE_UID).set({ isAdmin: true }));
  await assertFails(aliceDb.collection("other_data").get());
});

// --- Happy Path: Sales Records ---
test("Authenticated user: can create, merge-update, query, and delete own sale record", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const docRef = aliceDb.collection("sales_records").doc("INV-001");

  await assertSucceeds(docRef.set(validSalePayload(ALICE_UID), { merge: true }));
  await assertSucceeds(
    docRef.set(
      { ...validSalePayload(ALICE_UID), paidAmount: 1200, dueAmount: 0, updatedAt: new Date(Date.now() - 500) },
      { merge: true }
    )
  );
  await assertSucceeds(aliceDb.collection("sales_records").where("userId", "==", ALICE_UID).get());
  await assertSucceeds(docRef.delete());
});

// --- Happy Path: Monthly Finances ---
test("Authenticated user: can create, merge-update, query, and delete own monthly finance", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const docRef = aliceDb.collection("monthly_finances").doc("FIN_EXPENSE_10");

  await assertSucceeds(docRef.set(validFinancePayload(ALICE_UID), { merge: true }));
  await assertSucceeds(
    docRef.set(
      { ...validFinancePayload(ALICE_UID), amount: 4200, updatedAt: new Date(Date.now() - 500) },
      { merge: true }
    )
  );
  await assertSucceeds(aliceDb.collection("monthly_finances").where("userId", "==", ALICE_UID).get());
  await assertSucceeds(docRef.delete());
});

// --- Happy Path: Connection Ping ---
test("Authenticated user: connection probe payload succeeds and cleans up", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const pingId = `PING_${ALICE_UID.slice(0, 8)}`;
  const pingRef = aliceDb.collection("sales_records").doc(pingId);
  await assertSucceeds(
    pingRef.set({
      invoiceNumber: pingId,
      totalAmount: 0,
      paidAmount: 0,
      dueAmount: 0,
      userId: ALICE_UID,
      customerName: "Connection Probe",
      itemsSummary: "Diagnostic",
      timestamp: 1765000000000,
      updatedAt: new Date(Date.now() - 1000),
    })
  );
  await assertSucceeds(pingRef.delete());
});

// --- Cross-User Isolation & Spoofing Tests ---
test("Cross-user isolation: Alice cannot read, list, update, or delete Bob's records", async () => {
  await testEnv.withSecurityRulesDisabled(async (context) => {
    const db = context.firestore();
    await db.collection("sales_records").doc("INV-BOB").set({
      invoiceNumber: "INV-BOB",
      totalAmount: 500,
      userId: BOB_UID,
    });
    await db.collection("monthly_finances").doc("FIN_INCOME_99").set({
      type: "INCOME",
      title: "Store Sale",
      amount: 4000,
      userId: BOB_UID,
    });
  });

  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertFails(aliceDb.collection("sales_records").doc("INV-BOB").get());
  await assertFails(aliceDb.collection("sales_records").get()); // unfiltered list
  await assertFails(aliceDb.collection("sales_records").where("userId", "==", BOB_UID).get());
  await assertFails(aliceDb.collection("sales_records").doc("INV-BOB").update({ paidAmount: 500 }));
  await assertFails(aliceDb.collection("sales_records").doc("INV-BOB").delete());

  await assertFails(aliceDb.collection("monthly_finances").doc("FIN_INCOME_99").get());
  await assertFails(aliceDb.collection("monthly_finances").get()); // unfiltered list
  await assertFails(aliceDb.collection("monthly_finances").doc("FIN_INCOME_99").delete());
});

test("Identity spoofing: Alice cannot create a record owned by Bob or missing userId", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertFails(aliceDb.collection("sales_records").doc("SPOOF-1").set(validSalePayload(BOB_UID)));

  const noUserPayload = validSalePayload(ALICE_UID);
  delete noUserPayload.userId;
  await assertFails(aliceDb.collection("sales_records").doc("NOUSER-1").set(noUserPayload));

  await assertFails(aliceDb.collection("monthly_finances").doc("SPOOF-FIN").set(validFinancePayload(BOB_UID)));
});

test("Immutability guard: Alice cannot reassign userId during an update", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const docRef = aliceDb.collection("sales_records").doc("INV-IMMUTABLE");
  await assertSucceeds(docRef.set(validSalePayload(ALICE_UID, "INV-IMMUTABLE")));
  await assertFails(docRef.update({ userId: BOB_UID }));
});

// --- Shadow Update & Schema Validation Tests ---
test("Shadow update: ghost fields are rejected on create and update", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertFails(
    aliceDb.collection("sales_records").doc("INV-GHOST").set({
      ...validSalePayload(ALICE_UID, "INV-GHOST"),
      isAdmin: true,
    })
  );

  const finRef = aliceDb.collection("monthly_finances").doc("FIN_SALE_22");
  await assertSucceeds(finRef.set(validFinancePayload(ALICE_UID, "SALE")));
  await assertFails(finRef.update({ isVerified: true }));
});

test("Value, timestamp & ID validation: invalid IDs, future timestamps, negative amounts, and invalid finance types fail", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertFails(
    aliceDb.collection("sales_records").doc("INV BAD ID!").set(validSalePayload(ALICE_UID, "INV BAD ID!"))
  );
  await assertFails(
    aliceDb.collection("sales_records").doc("INV-FUTURE").set({
      ...validSalePayload(ALICE_UID, "INV-FUTURE"),
      updatedAt: new Date(Date.now() + 60000),
    })
  );
  await assertFails(
    aliceDb.collection("sales_records").doc("INV-NEG").set({
      ...validSalePayload(ALICE_UID, "INV-NEG"),
      totalAmount: -50,
    })
  );
  await assertFails(
    aliceDb.collection("monthly_finances").doc("FIN_BAD_1").set({
      ...validFinancePayload(ALICE_UID, "UNKNOWN_TYPE"),
    })
  );
  await assertFails(
    aliceDb.collection("monthly_finances").doc("FIN_NEG_1").set({
      ...validFinancePayload(ALICE_UID, "EXPENSE"),
      amount: -100,
    })
  );
});

// --- Self Train Data Rules Tests ---
test("Self Train Data: unauthenticated denied, owner CRUD allowed, cross-user isolated, and schema validated", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("self_train_data").doc("TRAIN_1").set(validSelfTrainPayload(ALICE_UID)));
  await assertFails(unauthDb.collection("self_train_data").where("userId", "==", ALICE_UID).get());

  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const docRef = aliceDb.collection("self_train_data").doc("TRAIN_1");
  await assertSucceeds(docRef.set(validSelfTrainPayload(ALICE_UID), { merge: true }));
  await assertSucceeds(
    docRef.set(
      { ...validSelfTrainPayload(ALICE_UID), isActive: false, updatedAt: new Date(Date.now() - 500) },
      { merge: true }
    )
  );
  await assertSucceeds(aliceDb.collection("self_train_data").where("userId", "==", ALICE_UID).get());

  // Cross-user isolation
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  await assertFails(bobDb.collection("self_train_data").doc("TRAIN_1").get());
  await assertFails(bobDb.collection("self_train_data").where("userId", "==", ALICE_UID).get());
  await assertFails(bobDb.collection("self_train_data").doc("TRAIN_1").update({ isActive: true }));
  await assertFails(bobDb.collection("self_train_data").doc("TRAIN_1").delete());

  // Schema validation: ghost field and empty title rejected
  await assertFails(
    aliceDb.collection("self_train_data").doc("TRAIN_GHOST").set({
      ...validSelfTrainPayload(ALICE_UID),
      extraField: "bad",
    })
  );
  await assertFails(
    aliceDb.collection("self_train_data").doc("TRAIN_EMPTY").set({
      ...validSelfTrainPayload(ALICE_UID, ""),
    })
  );

  // Clean up own entry succeeds
  await assertSucceeds(docRef.delete());
});

