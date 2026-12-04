const path = require('node:path');
const mineflayer = require(process.env.HEADLESS_MINEFLAYER_PATH || path.join(__dirname, 'node_modules', 'mineflayer'));

const version = process.argv[2];
const host = process.argv[3] || '127.0.0.1';
const port = Number(process.argv[4] || 25565);
const wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

if (!version) throw new Error('Usage: node player-check.js <minecraft-version> [host] [port]');

function connect(username, clients) {
  return new Promise((resolve, reject) => {
    const bot = mineflayer.createBot({ host, port, username, auth: 'offline', version });
    const messages = [];
    const client = { bot, messages };
    clients.push(client);
    let spawned = false;
    const timeout = setTimeout(() => {
      bot.end('spawn timed out');
      reject(new Error(`${username} spawn timed out`));
    }, 45_000);
    bot.on('messagestr', (message) => messages.push(String(message)));
    bot.once('spawn', () => {
      spawned = true;
      clearTimeout(timeout);
      resolve(client);
    });
    bot.on('kicked', (reason) => {
      if (!spawned) {
        clearTimeout(timeout);
        const message = typeof reason === 'string' ? reason : JSON.stringify(reason);
        reject(new Error(`${username} was kicked: ${message}`));
      }
    });
    bot.on('error', (error) => {
      if (!spawned) {
        clearTimeout(timeout);
        reject(error);
      }
    });
  });
}

async function command(client, value) {
  const start = client.messages.length;
  client.bot.chat(value);
  await wait(1_500);
  return client.messages.slice(start);
}

(async () => {
  const clients = [];
  try {
    const guest = await connect('metricsguest', clients);
    const guestStatus = await command(guest, '/aserith status');
    const guestReload = await command(guest, '/aserith reload');
    const denied = (messages) => messages.some((message) =>
      /permission|unknown or incomplete|incomplete command|not allowed|no such command/i.test(message));
    const leakedToGuest = [...guestStatus, ...guestReload].some((message) =>
      /Aserith metrics:|Destination\s+\d+:/i.test(message));
    if (!denied(guestStatus) || !denied(guestReload) || leakedToGuest) {
      throw new Error(`guest permission check failed: ${JSON.stringify({ guestStatus, guestReload, leakedToGuest })}`);
    }

    const admin = await connect('metricsadmin', clients);
    const observer = await connect('metricsobserver', clients);

    const observerStart = observer.messages.length;
    const adminStatus = await command(admin, '/aserith status');
    const adminStatusText = adminStatus.join('\n');
    if (!/Aserith metrics:/i.test(adminStatusText) || !/Destination\s+1:/i.test(adminStatusText)) {
      throw new Error(`admin did not receive status output (uuid ${admin.bot.player.uuid}): ${JSON.stringify(adminStatus)}`);
    }
    const observerLeak = observer.messages.slice(observerStart).some((message) =>
      /Aserith metrics:|Destination\s+\d+:/i.test(message));
    if (observerLeak) throw new Error('admin status reply reached the observer');

    const adminReload = await command(admin, '/aserith reload');
    if (!/Reloaded:/i.test(adminReload.join('\n'))) {
      throw new Error(`admin did not receive reload output: ${JSON.stringify(adminReload)}`);
    }
    const reloadObserverLeak = observer.messages.slice(observerStart).some((message) =>
      /Reloaded:/i.test(message));
    if (reloadObserverLeak) throw new Error('admin reload reply reached the observer');

    console.log(JSON.stringify({
      version,
      guestStatusDenied: true,
      guestReloadDenied: true,
      adminStatusReceived: true,
      adminReloadReceived: true,
      repliesPrivateToCaller: true,
    }));
  } finally {
    for (const client of clients) {
      try { client.bot.quit(); } catch {}
    }
  }
})().catch((error) => {
  console.error(error.stack || error);
  process.exitCode = 1;
});
