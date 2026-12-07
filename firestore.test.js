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
const ADMIN_UID = "admin_uid_001";
const DEVICE_UID = "device_uid_002";
const DEVICE_ID = "6dd5d3302b8e4b06a316c30a29d3d248";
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

function validDevicePayload(ownerUid = DEVICE_UID, adminUid = ADMIN_UID, now = new Date(Date.now() - 2000)) {
  return {
    deviceId: DEVICE_ID,
    ownerUid,
    adminUid,
    deviceName: "Realme RMX3851",
    transferActive: true,
    smsCount: 0,
    createdAt: now,
    updatedAt: now,
  };
}

function validDeviceMessagePayload(ownerUid = DEVICE_UID, adminUid = ADMIN_UID, now = new Date(Date.now() - 2000)) {
  return {
    deviceId: DEVICE_ID,
    ownerUid,
    adminUid,
    deviceName: "Realme RMX3851",
    address: "AD-HOUSNG-S",
    body: "5887 is your OTP on Housing.com.",
    direction: "INBOX",
    smsTimestampMs: Date.now() - 5000,
    createdAt: now,
  };
}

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

test("app_config/admin allows admin claim, device lookup, and blocks hijack or unauth reads", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const adminDb = testEnv.authenticatedContext(ADMIN_UID, { email: "m__@smsbridge.app" }).firestore();
  const deviceDb = testEnv.authenticatedContext(DEVICE_UID, { email: "dev_6dd5d3302b8e@smsbridge.app" }).firestore();
  const eveDb = testEnv.authenticatedContext(EVE_UID, { email: "eve@example.com" }).firestore();
  const now = new Date(Date.now() - 2000);

  // Unauthenticated cannot read app_config/admin
  await assertFails(unauthDb.collection("app_config").doc("admin").get());

  // Device service account cannot claim app_config/admin
  await assertFails(
    deviceDb.collection("app_config").doc("admin").set({
      adminUid: DEVICE_UID,
      adminUsername: "dev_6dd5d3302b8e",
      createdAt: now,
      updatedAt: now,
    })
  );

  // Admin creates app_config/admin
  await assertSucceeds(
    adminDb.collection("app_config").doc("admin").set({
      adminUid: ADMIN_UID,
      adminUsername: "m__",
      createdAt: now,
      updatedAt: now,
    })
  );

  // Device can read app_config/admin (get only, list denied)
  await assertSucceeds(deviceDb.collection("app_config").doc("admin").get());
  await assertFails(deviceDb.collection("app_config").get());

  // Eve cannot overwrite existing app_config/admin
  await assertFails(
    eveDb.collection("app_config").doc("admin").update({
      adminUid: EVE_UID,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Admin can update adminUsername & updatedAt
  await assertSucceeds(
    adminDb.collection("app_config").doc("admin").update({
      adminUsername: "m__",
      updatedAt: new Date(Date.now() - 1000),
    })
  );
});

test("devices and device messages isolate sender + admin and support remote pause/resume", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const deviceDb = testEnv.authenticatedContext(DEVICE_UID, { email: "dev_6dd5d3302b8e@smsbridge.app" }).firestore();
  const adminDb = testEnv.authenticatedContext(ADMIN_UID, { email: "m__@smsbridge.app" }).firestore();
  const eveDb = testEnv.authenticatedContext(EVE_UID, { email: "eve@example.com" }).firestore();
  const now = new Date(Date.now() - 2000);

  // Unauthenticated cannot read or write devices
  await assertFails(unauthDb.collection("devices").doc(DEVICE_ID).get());
  await assertFails(unauthDb.collection("devices").get());
  await assertFails(unauthDb.collection("devices").doc(DEVICE_ID).set(validDevicePayload()));

  // Non-existent doc get by authenticated device does not crash on registration check
  await assertSucceeds(deviceDb.collection("devices").doc(DEVICE_ID).get());

  // Device registers itself
  const deviceRef = deviceDb.collection("devices").doc(DEVICE_ID);
  await assertSucceeds(deviceRef.set(validDevicePayload()));

  // Device uploads incoming SMS message
  const msgRef = deviceRef.collection("messages").doc("sms_101");
  await assertSucceeds(msgRef.set(validDeviceMessagePayload()));

  // Device updates smsCount & lastSmsAt
  await assertSucceeds(
    deviceRef.update({
      smsCount: 1,
      lastSmsAt: new Date(Date.now() - 1000),
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Device queries its own messages (matches allow list)
  await assertSucceeds(
    deviceRef.collection("messages").where("ownerUid", "==", DEVICE_UID).get()
  );

  // Admin queries assigned devices and reads their messages
  await assertSucceeds(
    adminDb.collection("devices").where("adminUid", "==", ADMIN_UID).get()
  );
  await assertSucceeds(
    adminDb.collection("devices").doc(DEVICE_ID).collection("messages")
      .where("adminUid", "==", ADMIN_UID)
      .get()
  );

  // Admin can remotely pause/resume transferActive
  await assertSucceeds(
    adminDb.collection("devices").doc(DEVICE_ID).update({
      transferActive: false,
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Admin cannot tamper with deviceName or ownerUid
  await assertFails(
    adminDb.collection("devices").doc(DEVICE_ID).update({
      deviceName: "Hacked",
      updatedAt: new Date(Date.now() - 400),
    })
  );

  // Eve cannot read device, list devices without matching filter, or read messages
  await assertFails(eveDb.collection("devices").doc(DEVICE_ID).get());
  await assertFails(eveDb.collection("devices").get());
  await assertFails(
    eveDb.collection("devices").doc(DEVICE_ID).collection("messages").doc("sms_101").get()
  );
  await assertFails(
    eveDb.collection("devices").doc(DEVICE_ID).collection("messages")
      .where("adminUid", "==", ADMIN_UID)
      .get()
  );
  // Future timestamp rejected
  await assertFails(
    deviceRef.collection("messages").doc("sms_future").set(
      validDeviceMessagePayload(DEVICE_UID, ADMIN_UID, new Date(Date.now() + 60000))
    )
  );
});

test("Users and usernames collections enforce ownership and block enumeration", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const now = new Date(Date.now() - 2000);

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

  await assertFails(
    aliceDb.collection("channels").doc("other_channel_id").set({
      ...validChannelPayload(ALICE_UID),
      isAdmin: true,
    })
  );

  await assertFails(
    aliceDb.collection("channels").doc("future_channel_id").set(
      validChannelPayload(ALICE_UID, [ALICE_UID], new Date(Date.now() + 60000))
    )
  );

  await assertSucceeds(
    channelRef.update({
      transferActive: false,
      messageCount: 1,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  await assertFails(
    channelRef.update({
      ownerUid: BOB_UID,
      updatedAt: new Date(Date.now() - 500),
    })
  );

  const msgRef = channelRef.collection("messages").doc("msg_1");
  await assertSucceeds(msgRef.set(validMessagePayload(ALICE_UID)));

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

  await assertSucceeds(bobDb.collection("channels").doc(CHANNEL_ID).get());
  await assertSucceeds(
    bobDb.collection("channels").doc(CHANNEL_ID).update({
      memberUids: [ALICE_UID, BOB_UID],
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  await assertFails(
    bobDb.collection("channels").doc(CHANNEL_ID).update({
      transferActive: false,
      updatedAt: new Date(Date.now() - 500),
    })
  );

  await assertFails(
    bobDb.collection("channels").doc(CHANNEL_ID).collection("messages").doc("msg_1").get()
  );

  await assertSucceeds(
    channelRefAlice.collection("messages").doc("msg_1").update({
      memberUids: [ALICE_UID, BOB_UID],
      updatedAt: new Date(Date.now() - 500),
    })
  );

  await assertSucceeds(
    bobDb.collection("channels").doc(CHANNEL_ID).collection("messages")
      .where("memberUids", "array-contains", BOB_UID)
      .get()
  );

  await assertFails(
    bobDb.collection("channels").doc(CHANNEL_ID).collection("messages").get()
  );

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
