import { chromium } from 'playwright';

const width = 1280;
const height = 720;
const readyTimeout = Math.min(60_000, Math.max(3_000, Number(process.env.FARMAP_CAMERA_PREVIEW_READY_MS) || 24_000));
const vendorPlay = 'span[title="播放/结束播放"]';
const wait = (milliseconds) => new Promise((resolve) => setTimeout(resolve, milliseconds));

async function previewUrl() {
  let input = '';
  for await (const chunk of process.stdin) {
    input += chunk.toString('utf8');
    if (input.length > 8192) throw new Error('INPUT_INVALID');
  }
  try {
    const url = new URL(input.trim());
    if (url.protocol === 'https:' || url.protocol === 'http:') return url.href;
  } catch {
    // The preview address may contain a token, so use a fixed diagnostic.
  }
  throw new Error('INPUT_INVALID');
}

async function openBrowser() {
  const executablePath = process.env.FARMAP_CAMERA_PREVIEW_CHROMIUM;
  const options = {
    headless: true,
    timeout: 10_000,
    args: [
      '--autoplay-policy=no-user-gesture-required',
      '--enable-unsafe-swiftshader',
      '--mute-audio',
      '--no-sandbox',
      '--disable-setuid-sandbox',
      '--disable-dev-shm-usage',
      '--disable-background-timer-throttling',
      '--disable-backgrounding-occluded-windows',
      '--disable-renderer-backgrounding',
      '--hide-scrollbars'
    ],
  };
  try {
    return await chromium.launch(executablePath ? { ...options, executablePath } : options);
  } catch {
    if (!executablePath) {
      const browser = await chromium.launch({ ...options, channel: 'chrome' }).catch(() => undefined);
      if (browser) return browser;
    }
    throw new Error('BROWSER_UNAVAILABLE');
  }
}

async function screenshotBox(frame, media, isHikCanvas) {
  const box = await media.boundingBox();
  if (!box) return null;
  let left = Math.max(0, box.x);
  let top = Math.max(0, box.y);
  let right = Math.min(width, box.x + box.width);
  let bottom = Math.min(height, box.y + box.height - (isHikCanvas ? 48 : 0));
  for (let child = frame; child.parentFrame(); child = child.parentFrame()) {
    const iframe = await (await child.frameElement()).boundingBox();
    if (!iframe) return null;
    left = Math.max(left, iframe.x);
    top = Math.max(top, iframe.y);
    right = Math.min(right, iframe.x + iframe.width);
    bottom = Math.min(bottom, iframe.y + iframe.height);
  }
  const clip = { x: Math.ceil(left), y: Math.ceil(top), width: Math.floor(right - left), height: Math.floor(bottom - top) };
  return clip.width >= 160 && clip.height >= 90 ? clip : null;
}

async function hasScenePixels(probe, jpeg) {
  if (!Buffer.isBuffer(jpeg) || jpeg.length < 1_024) return false;
  return probe.evaluate(async (encoded) => {
    const sample = new Image();
    sample.src = 'data:image/jpeg;base64,' + encoded;
    await sample.decode();
    const canvas = document.createElement('canvas');
    canvas.width = 48;
    canvas.height = 32;
    const ctx = canvas.getContext('2d');
    ctx.drawImage(sample, 0, 0, 48, 32);
    const { data } = ctx.getImageData(0, 0, 48, 32);
    let texturedTiles = 0;
    // Testing local variation across the frame rejects blank players and isolated spinners or labels.
    for (let top = 0; top < 32; top += 8) {
      for (let left = 0; left < 48; left += 12) {
        let min = 255;
        let max = 0;
        for (let y = top + 1; y < top + 7; y++) {
          for (let x = left + 1; x < left + 11; x++) {
            const i = (y * 48 + x) * 4;
            const luma = .21 * data[i] + .72 * data[i + 1] + .07 * data[i + 2];
            min = Math.min(min, luma);
            max = Math.max(max, luma);
          }
        }
        if (max - min >= 12) texturedTiles++;
      }
    }
    return texturedTiles >= 6;
  }, jpeg.toString('base64'));
}

async function hasVisiblePixels(probe, jpeg) {
  if (!Buffer.isBuffer(jpeg) || jpeg.length < 1_024) return false;
  return probe.evaluate(async (encoded) => {
    const sample = new Image();
    sample.src = 'data:image/jpeg;base64,' + encoded;
    await sample.decode();
    const canvas = document.createElement('canvas');
    canvas.width = 48;
    canvas.height = 32;
    const ctx = canvas.getContext('2d');
    ctx.drawImage(sample, 0, 0, 48, 32);
    const { data } = ctx.getImageData(0, 0, 48, 32);
    let sum = 0;
    let sumSq = 0;
    for (let i = 0; i < data.length; i += 4) {
      const luma = .21 * data[i] + .72 * data[i + 1] + .07 * data[i + 2];
      sum += luma;
      sumSq += luma * luma;
    }
    const count = data.length / 4;
    const mean = sum / count;
    const variance = sumSq / count - mean * mean;
    return mean > 6 && variance > 12;
  }, jpeg.toString('base64')).catch(() => false);
}

async function capturePlayerFrame(page, probe, timeout) {
  const deadline = Date.now() + timeout;
  let best = null;
  let bestVisible = false;
  while (Date.now() < deadline) {
    const payload = await page.evaluate(() => new Promise((resolve) => {
      if (typeof window.decoder === 'undefined' || !window.decoder) {
        resolve(null);
        return;
      }
      let settled = false;
      const finish = (value) => {
        if (!settled) {
          settled = true;
          resolve(value);
        }
      };
      const timer = setTimeout(() => finish(null), 3_500);
      try {
        // The EZUIKit player owns the decoded frame. Its capture API returns
        // the frame bytes directly, avoiding WebGL/CSS screenshot pitfalls.
        window.decoder.capturePicture(0, 'frame', (data) => {
          clearTimeout(timer);
          if (!data || !data.fileUint8Array) {
            finish(null);
            return;
          }
          const bytes = data.fileUint8Array instanceof Uint8Array
            ? data.fileUint8Array
            : new Uint8Array(data.fileUint8Array);
          if (bytes.length < 8 || bytes[0] !== 0xFF || bytes[1] !== 0xD8) {
            finish(null);
            return;
          }
          let binary = '';
          const chunk = 0x8000;
          for (let index = 0; index < bytes.length; index += chunk) {
            binary += String.fromCharCode.apply(null, bytes.subarray(index, index + chunk));
          }
          finish({ base64: btoa(binary), length: bytes.length });
        }, true);
      } catch {
        finish(null);
      }
    })).catch(() => null);

    if (payload?.base64) {
      const buffer = Buffer.from(payload.base64, 'base64');
      if (buffer.length >= 8 && buffer[0] === 0xFF && buffer[1] === 0xD8
          && buffer[buffer.length - 2] === 0xFF && buffer[buffer.length - 1] === 0xD9) {
        if (!best || buffer.length > best.length) best = buffer;
        if (buffer.length >= 8_000 && await hasVisiblePixels(probe, buffer)) {
          bestVisible = true;
          return buffer;
        }
      }
    }
    await wait(700);
  }
  return bestVisible ? best : null;
}

async function loginVisible(page) {
  for (const frame of page.frames()) {
    try {
      const found = await frame.evaluate(() => {
        const visible = (element) => {
          const rect = element.getBoundingClientRect();
          const style = getComputedStyle(element);
          return rect.width >= 2 && rect.height >= 2 && style.display !== 'none'
            && style.visibility !== 'hidden' && Number(style.opacity) > 0.05;
        };
        if ([...document.querySelectorAll('input[type="password"]')].some(visible)) return true;
        const text = (document.body?.innerText || '').slice(0, 12_000);
        return /(请先?登录|登录已失效|登录超时|登录已过期|账号登录|扫码登录|session expired|sign in to continue|log in to continue)/i.test(text);
      });
      if (found) return true;
    } catch {
      // A frame can be replaced while the player is starting.
    }
  }
  return false;
}

async function unloadedVisible(frame) {
  return frame.evaluate(() => {
    const text = (document.body?.innerText || '').slice(0, 8_000);
    return /(加载中|正在加载|连接中|缓冲中|设备离线|设备不在线|视频加载失败|无法连接|loading|connecting|please wait|no signal)/i.test(text);
  });
}

async function frameCandidates(frame) {
  const media = frame.locator('video:visible, canvas:visible');
  const count = Math.min(await media.count(), 12);
  const candidates = [];
  for (let index = 0; index < count; index++) {
    const locator = media.nth(index);
    let info;
    try {
      info = await locator.evaluate((element) => {
        const rect = element.getBoundingClientRect();
        const video = element.tagName === 'VIDEO';
        const quality = video ? element.getVideoPlaybackQuality?.() : null;
        return {
          video,
          hik: element.matches('canvas.play-window'),
          ready: !video || element.readyState >= 2 && element.videoWidth >= 160
            && element.videoHeight >= 90 && !element.ended
            && (!element.paused || element.currentTime > 0.02 || Number(quality?.totalVideoFrames) > 0),
          area: rect.width * rect.height
        };
      });
    } catch {
      continue;
    }
    if (!info.ready || info.area < 160 * 90) continue;
    candidates.push({ locator, ...info });
  }
  candidates.sort((left, right) => right.area - left.area);
  return candidates;
}

async function renderedFrame(page, probe, frame, waiting, attemptedPlayback) {
  let unloaded = false;
  try {
    unloaded = await unloadedVisible(frame);
  } catch {
    return null;
  }
  for (const candidate of await frameCandidates(frame)) {
    if (unloaded && !candidate.video) continue;
    const clip = await screenshotBox(frame, candidate.locator, candidate.hik).catch(() => null);
    if (!clip) continue;
    try {
      // Hikvision composites WebGL frames directly. Reading the canvas pixels may see its cleared drawing buffer.
      const jpeg = await page.screenshot({ type: 'jpeg', quality: 82, clip, timeout: 3_000 });
      if (await hasScenePixels(probe, jpeg)) return jpeg;
    } catch {
      // The candidate may detach while its frame is replaced.
    }
  }
  if (waiting > 1_200 && !attemptedPlayback.has(frame)) {
    const play = frame.locator(vendorPlay + ':visible').first();
    if (await play.count()) {
      attemptedPlayback.add(frame);
      await play.click({ timeout: 1_000 });
    } else if (await frame.locator('video').count()) {
      attemptedPlayback.add(frame);
      await frame.locator('video').first().evaluate((video) => {
        video.muted = true;
        void video.play().catch(() => {});
      });
    }
  }
  return null;
}

let browser;
let context;
let done = false;
const watchdog = setTimeout(() => {
  if (done) return;
  process.stderr.write('CAMERA_PREVIEW TIMEOUT\n');
  const exit = () => process.exit(70);
  if (browser) browser.close().catch(() => {}).finally(exit);
  else exit();
  setTimeout(exit, 1_000);
}, Math.min(60_000, readyTimeout + 36_000));

try {
  const url = await previewUrl();
  browser = await openBrowser();
  context = await browser.newContext({ viewport: { width, height }, locale: 'zh-CN' });
  const probe = await context.newPage();
  const page = await context.newPage();
  const response = await page.goto(url, { waitUntil: 'domcontentloaded', timeout: 12_000 });
  if (!response?.ok()) throw new Error('PREVIEW_UNAVAILABLE');
  // Prefer the vendor player's own capture API. The fallback screenshot path
  // remains for pages that do not expose EZUIKit's decoder.
  let frame = await capturePlayerFrame(page, probe, Math.min(12_000, readyTimeout));
  if (!frame) {
    const start = Date.now();
    const screenshotBudget = Math.min(20_000, readyTimeout);
    const attemptedPlayback = new WeakSet();
    while (!frame && Date.now() - start < screenshotBudget) {
      if (await loginVisible(page).catch(() => false)) {
        throw new Error('LOGIN_REQUIRED');
      }
      for (const player of page.frames().slice(0, 16)) {
        // Player iframes can be replaced during startup. Try the new frame on the next pass.
        frame = await renderedFrame(page, probe, player, Date.now() - start, attemptedPlayback).catch(() => null);
        if (frame) break;
      }
      if (!frame) await wait(350);
    }
  }
  if (!frame) throw new Error('MEDIA_TIMEOUT');
  await new Promise((resolve, reject) => process.stdout.write(frame, (error) => error ? reject(error) : resolve()));
  done = true;
} catch (error) {
  const known = ['INPUT_INVALID', 'BROWSER_UNAVAILABLE', 'PREVIEW_UNAVAILABLE', 'LOGIN_REQUIRED', 'MEDIA_TIMEOUT'];
  process.stderr.write('CAMERA_PREVIEW ' + (known.includes(error.message) ? error.message : 'CAPTURE_FAILED') + '\n');
  process.exitCode = 1;
} finally {
  clearTimeout(watchdog);
  if (context) await Promise.race([context.close().catch(() => {}), wait(2_000)]);
  if (browser) await Promise.race([browser.close().catch(() => {}), wait(3_000)]);
}
