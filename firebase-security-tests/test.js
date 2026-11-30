const { initializeTestEnvironment, assertFails, assertSucceeds } = require('@firebase/rules-unit-testing');
const fs = require('fs');

let testEnv;

before(async () => {
  testEnv = await initializeTestEnvironment({
    projectId: 'divide-dac14',
    database: {
      host: '127.0.0.1',
      port: 9000,
      rules: fs.readFileSync('database.rules.json', 'utf8'),
    }
  });
});

after(async () => {
  await testEnv.cleanup();
});

beforeEach(async () => {
  await testEnv.clearDatabase();
});

describe('Divide WebRTC Signaling Rules', () => {

  it('Creator can create a room by setting host and createdBy', async () => {
    const db = testEnv.authenticatedContext('alice').database();

    await assertSucceeds(db.ref('rooms/room1').set({
      createdBy: 'alice',
      host: 'alice',
      status: 'waiting'
    }));
  });

  it('Cannot create a room with missing host', async () => {
    const db = testEnv.authenticatedContext('alice').database();

    await assertFails(db.ref('rooms/room1').set({
      createdBy: 'alice',
      status: 'waiting'
    }));
  });

  it('Guest can join if room exists and guest slot is empty', async () => {
    // Setup existing room
    await testEnv.withSecurityRulesDisabled(async (context) => {
      await context.database().ref('rooms/room1').set({
        createdBy: 'alice',
        host: 'alice',
        status: 'waiting'
      });
    });

    const guestDb = testEnv.authenticatedContext('bob').database();

    await assertSucceeds(guestDb.ref('rooms/room1/guest').set('bob'));
  });

  it('Third member cannot join a full room (guest slot occupied)', async () => {
    // Setup full room
    await testEnv.withSecurityRulesDisabled(async (context) => {
      await context.database().ref('rooms/room1').set({
        createdBy: 'alice',
        host: 'alice',
        guest: 'bob'
      });
    });

    const intruderDb = testEnv.authenticatedContext('charlie').database();

    await assertFails(intruderDb.ref('rooms/room1/guest').set('charlie'));
  });

  it('Only host can publish offer', async () => {
    await testEnv.withSecurityRulesDisabled(async (context) => {
      await context.database().ref('rooms/room1').set({
        createdBy: 'alice', host: 'alice', guest: 'bob'
      });
    });

    const hostDb = testEnv.authenticatedContext('alice').database();
    const guestDb = testEnv.authenticatedContext('bob').database();

    // Guest fails
    await assertFails(guestDb.ref('rooms/room1/offer').set({ type: 'offer', sdp: 'dummy' }));

    // Host succeeds
    await assertSucceeds(hostDb.ref('rooms/room1/offer').set({ type: 'offer', sdp: 'dummy' }));
  });

  it('Only guest can publish answer', async () => {
    await testEnv.withSecurityRulesDisabled(async (context) => {
      await context.database().ref('rooms/room1').set({
        createdBy: 'alice', host: 'alice', guest: 'bob'
      });
    });

    const hostDb = testEnv.authenticatedContext('alice').database();
    const guestDb = testEnv.authenticatedContext('bob').database();

    // Host fails
    await assertFails(hostDb.ref('rooms/room1/answer').set({ type: 'answer', sdp: 'dummy' }));

    // Guest succeeds
    await assertSucceeds(guestDb.ref('rooms/room1/answer').set({ type: 'answer', sdp: 'dummy' }));
  });

  it('Users can only publish ICE candidates under their own UID', async () => {
    await testEnv.withSecurityRulesDisabled(async (context) => {
      await context.database().ref('rooms/room1').set({
        createdBy: 'alice', host: 'alice', guest: 'bob'
      });
    });

    const guestDb = testEnv.authenticatedContext('bob').database();

    // Cannot write to Alice's candidates
    await assertFails(guestDb.ref('rooms/room1/candidates/alice/cand1').set({ sdpMid: 'audio' }));

    // Succeeds writing to Bob's candidates
    await assertSucceeds(guestDb.ref('rooms/room1/candidates/bob/cand1').set({ sdpMid: 'audio' }));
  });
});
