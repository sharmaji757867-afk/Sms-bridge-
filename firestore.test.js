const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_uid_123";
const BOB_UID = "bob_uid_456";
const EVE_UID = "eve_uid_789";
const CHANNEL_ID = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90";

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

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

function validChannelPayload(ownerUid, memberUids = [ownerUid], now = new Date(Date.now() - 2000)) {
  return {
    ownerUid,
    username: "myphone1",
    salt: "c2FsdDEyMzQ1Njc4OTAxMjM0NTY=",
    memberUids,
    transferActive: true,
    messageCount: 0,
    createdAt: now,
    updatedAt: now,
  };
}

function validMessagePayload(ownerUid, memberUids = [ownerUid], now = new Date(Date.now() - 2000)) {
  return {
    channelId: CHANNEL_ID,
    ownerUid,
    memberUids,
    encryptedAddress: "ivBase64:cipherBase64Addr",
    encryptedBody: "ivBase64:cipherBase64Body",
    direction: "INBOX",
    smsTimestampMs: Date.now() - 5000,
    createdAt: now,
    updatedAt: now,
  };
}

test("Users and usernames collections enforce ownership and block enumeration", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const now = new Date(Date.now() - 2000);

  // Alice creates her own profile and username claim
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).set({
      userId: ALICE_UID,
      username: "alice_phone",
      email: "alice@example.com",
      adminUid: BOB_UID,
      createdAt: now,
      updatedAt: now,
    })
  );
  await assertSucceeds(
    aliceDb.collection("usernames").doc("alice_phone").set({
      uid: ALICE_UID,
      username: "alice_phone",
      email: "alice@example.com",
      createdAt: now,
      updatedAt: now,
    })
  );

  // Bob cannot read or overwrite Alice's profile or overwrite/delete her username
  await assertFails(bobDb.collection("users").doc(ALICE_UID).get());
  await assertFails(
    bobDb.collection("usernames").doc("alice_phone").set({
      uid: BOB_UID,
      username: "alice_phone",
      email: "bob@example.com",
      createdAt: now,
      updatedAt: now,
    })
  );
  await assertFails(bobDb.collection("usernames").doc("alice_phone").delete());

  // Unauthenticated cannot list usernames, write usernames, or read user profiles
  await assertFails(unauthDb.collection("usernames").get());
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).get());
  await assertFails(
    unauthDb.collection("usernames").doc("hacked").set({
      uid: ALICE_UID,
      username: "hacked",
      email: "hack@example.com",
      createdAt: now,
      updatedAt: now,
    })
  );

  // Exact single-document lookup succeeds for login resolution
  await assertSucceeds(unauthDb.collection("usernames").doc("alice_phone").get());
});

test("Unauthenticated user cannot read or write channels or messages", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("channels").doc(CHANNEL_ID).get());
  await assertFails(unauthDb.collection("channels").get());
  await assertFails(
    unauthDb.collection("channels").doc(CHANNEL_ID).set(validChannelPayload(ALICE_UID))
  );
  await assertFails(
    unauthDb.collection("channels").doc(CHANNEL_ID).collection("messages").get()
  );
});

test("Owner can create channel, upload messages, and update transferActive", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const channelRef = aliceDb.collection("channels").doc(CHANNEL_ID);

  await assertSucceeds(channelRef.set(validChannelPayload(ALICE_UID)));

  // Reject ghost field on channel create
  await assertFails(
    aliceDb.collection("channels").doc("other_channel_id").set({
      ...validChannelPayload(ALICE_UID),
      isAdmin: true,
    })
  );

  // Reject future timestamp
  await assertFails(
    aliceDb.collection("channels").doc("future_channel_id").set(
      validChannelPayload(ALICE_UID, [ALICE_UID], new Date(Date.now() + 60000))
    )
  );

  // Owner updates transferActive & messageCount
  await assertSucceeds(
    channelRef.update({
      transferActive: false,
      messageCount: 1,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Reject immutable ownerUid or createdAt mutation
  await assertFails(
    channelRef.update({
      ownerUid: BOB_UID,
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Owner writes message
  const msgRef = channelRef.collection("messages").doc("msg_1");
  await assertSucceeds(msgRef.set(validMessagePayload(ALICE_UID)));

  // Reject message with extra @DocumentId id field
  await assertFails(
    channelRef.collection("messages").doc("msg_2").set({
      id: "msg_2",
      ...validMessagePayload(ALICE_UID),
    })
  );
});

test("Receiver device can join channel memberUids and query shared messages", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const eveDb = testEnv.authenticatedContext(EVE_UID).firestore();

  const channelRefAlice = aliceDb.collection("channels").doc(CHANNEL_ID);
  await assertSucceeds(channelRefAlice.set(validChannelPayload(ALICE_UID)));
  await assertSucceeds(
    channelRefAlice.collection("messages").doc("msg_1").set(validMessagePayload(ALICE_UID))
  );

  // Bob reads channel metadata by exact channelId, then joins memberUids
  await assertSucceeds(bobDb.collection("channels").doc(CHANNEL_ID).get());
  await assertSucceeds(
    bobDb.collection("channels").doc(CHANNEL_ID).update({
      memberUids: [ALICE_UID, BOB_UID],
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Bob cannot tamper with ownerUid, salt, or transferActive while joining
  await assertFails(
    bobDb.collection("channels").doc(CHANNEL_ID).update({
      transferActive: false,
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Before Alice propagates BOB_UID to msg_1, Bob cannot read msg_1
  await assertFails(
    bobDb.collection("channels").doc(CHANNEL_ID).collection("messages").doc("msg_1").get()
  );

  // Alice propagates memberUids onto msg_1
  await assertSucceeds(
    channelRefAlice.collection("messages").doc("msg_1").update({
      memberUids: [ALICE_UID, BOB_UID],
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Bob can now query messages with array-contains filter matching rule
  await assertSucceeds(
    bobDb.collection("channels").doc(CHANNEL_ID).collection("messages")
      .where("memberUids", "array-contains", BOB_UID)
      .get()
  );

  // Unfiltered list query fails for everyone
  await assertFails(
    bobDb.collection("channels").doc(CHANNEL_ID).collection("messages").get()
  );

  // Eve (non-member) cannot read msg_1, run unfiltered list, or query for ALICE_UID's messages
  await assertFails(
    eveDb.collection("channels").doc(CHANNEL_ID).collection("messages").doc("msg_1").get()
  );
  await assertFails(
    eveDb.collection("channels").doc(CHANNEL_ID).collection("messages").get()
  );
  await assertFails(
    eveDb.collection("channels").doc(CHANNEL_ID).collection("messages")
      .where("memberUids", "array-contains", ALICE_UID)
      .get()
  );
  const eveSnap = await assertSucceeds(
    eveDb.collection("channels").doc(CHANNEL_ID).collection("messages")
      .where("memberUids", "array-contains", EVE_UID)
      .get()
  );
  if (!eveSnap.empty) {
    throw new Error("Expected Eve's query to return 0 documents");
  }
});
