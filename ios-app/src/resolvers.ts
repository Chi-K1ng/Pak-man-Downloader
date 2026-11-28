// Port of the Android app's Resolvers.kt / YouTube.kt: turns a link into one or
// two direct file URLs. Pure TypeScript with the HTTP layer passed in, so it runs
// on the phone (native HTTP) and in Node (tests/live.ts) unchanged.

export type Site = 'TikTok' | 'Facebook' | 'Instagram' | 'YouTube' | 'Reddit' | 'Snapchat';
export type AccountSite = 'Facebook' | 'Instagram' | 'Reddit';

/** googlevideo ignores `Range:` headers and wants `&range=a-b` in the query. */
export type RangeMode = 'header' | 'query';

export interface Stream {
  url: string;
  bytes: number; // 0 when the site doesn't say up front
  rangeMode: RangeMode;
  headers: Record<string, string>;
}

export interface Media {
  site: Site;
  title: string;
  video: Stream;
  audio?: Stream; // set when picture and sound are separate files
  quality: string;
}

export interface HttpRequest {
  url: string;
  method?: string;
  headers?: Record<string, string>;
  body?: string;
}
export interface HttpResponse {
  status: number;
  url: string; // after redirects
  body: string;
}
export interface Http {
  send(req: HttpRequest): Promise<HttpResponse>;
  isSignedIn(site: AccountSite): Promise<boolean>;
  cookieValue(site: AccountSite, name: string): Promise<string | null>;
}

export class NeedsSignIn extends Error {}

export const DESKTOP_UA =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/142.0.0.0 Safari/537.36';
export const MOBILE_UA =
  'Mozilla/5.0 (iPhone; CPU iPhone OS 18_7 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Mobile/15E148 Safari/604.1';
const REDDIT_UA = 'ios:com.chiking.pakman:v2.0 (open-source video downloader)';

const stream = (
  url: string,
  headers: Record<string, string> = { 'User-Agent': DESKTOP_UA },
  rangeMode: RangeMode = 'header',
  bytes = 0
): Stream => ({ url, headers, rangeMode, bytes });

export function extractUrl(text: string): string | null {
  return /https?:\/\/\S+/.exec(text)?.[0] ?? null;
}

function parse(url: string): { host: string; path: string; query: string } {
  const m = /^https?:\/\/(?:[^/?#@]*@)?([^/:?#]+)(?::\d+)?([^?#]*)(?:\?([^#]*))?/i.exec(url);
  return { host: (m?.[1] ?? '').toLowerCase(), path: m?.[2] ?? '', query: m?.[3] ?? '' };
}

export function siteOf(url: string): Site | null {
  const { host } = parse(url);
  const on = (d: string) => host === d || host.endsWith('.' + d);
  if (on('tiktok.com')) return 'TikTok';
  if (on('facebook.com') || on('fb.watch') || on('fb.com')) return 'Facebook';
  if (on('instagram.com') || on('instagr.am')) return 'Instagram';
  if (on('youtu.be') || on('youtube.com') || on('youtube-nocookie.com')) return 'YouTube';
  if (on('reddit.com') || on('redd.it')) return 'Reddit';
  if (on('snapchat.com')) return 'Snapchat';
  return null;
}

/** Undoes the escaping inline JSON carries when embedded in a page. */
export function unescapeJson(s: string): string {
  return s
    .replace(/\\\//g, '/')
    .replace(/\\\\/g, '\\')
    .replace(/\\u([0-9a-fA-F]{4})/g, (_, h) => String.fromCharCode(parseInt(h, 16)));
}

const errorText = (e: unknown) => (e instanceof Error ? e.message : String(e));

export class Resolver {
  private http: Http;
  private visitor: string | null = null;

  constructor(http: Http) {
    this.http = http;
  }

  async resolve(url: string): Promise<Media> {
    switch (siteOf(url)) {
      case 'TikTok': return this.tiktok(url);
      case 'Facebook': return this.facebook(url);
      case 'Instagram': return this.instagram(url);
      case 'YouTube': return this.youtube(url);
      case 'Reddit': return this.reddit(url);
      case 'Snapchat': return this.snapchat(url);
      default: throw new Error('unsupported link');
    }
  }

  private async ok(req: HttpRequest): Promise<HttpResponse> {
    const r = await this.http.send(req);
    if (r.status < 200 || r.status > 299) throw new Error(`HTTP ${r.status}`);
    return r;
  }

  /** A page request that looks like a real browser navigation. */
  private page(url: string, ua = DESKTOP_UA): Promise<HttpResponse> {
    return this.ok({
      url,
      headers: {
        'User-Agent': ua,
        Accept: 'text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8',
        'Accept-Language': 'en-US,en;q=0.9',
        'Upgrade-Insecure-Requests': '1',
        'Sec-Fetch-Site': 'none',
        'Sec-Fetch-Mode': 'navigate',
        'Sec-Fetch-User': '?1',
        'Sec-Fetch-Dest': 'document',
      },
    });
  }

  // ------------------------------------------------------------------ TikTok

  /**
   * TikTok's own page embeds the clean play address, which only answers with the
   * cookies from that page load plus a TikTok Referer. tikwm.com is the fallback.
   */
  private async tiktok(url: string): Promise<Media> {
    let direct: unknown;
    try {
      return await this.tiktokFromPage(url);
    } catch (e) {
      direct = e;
    }
    try {
      return await this.tiktokFromTikwm(url);
    } catch (e) {
      throw new Error(errorText(e) || errorText(direct));
    }
  }

  private async tiktokFromPage(url: string): Promise<Media> {
    const { body } = await this.page(url);
    const blob = /<script id="__UNIVERSAL_DATA_FOR_REHYDRATION__"[^>]*>([\s\S]*?)<\/script>/.exec(body)?.[1];
    if (!blob) throw new Error('no video data on the page');
    const item = JSON.parse(blob)?.__DEFAULT_SCOPE__?.['webapp.video-detail']?.itemInfo?.itemStruct;
    if (!item) throw new Error('video details missing');
    if (!item.video) throw new Error('not a video post');
    let best: string | null = null;
    let bestRate = -1;
    for (const r of item.video.bitrateInfo ?? []) {
      const u = r?.PlayAddr?.UrlList?.[0];
      if (u && (r.Bitrate ?? 0) > bestRate) {
        best = u;
        bestRate = r.Bitrate ?? 0;
      }
    }
    const play = best || item.video.playAddr;
    if (!play) throw new Error('no play address');
    return {
      site: 'TikTok',
      title: item.desc ?? '',
      quality: '',
      video: stream(play, { 'User-Agent': DESKTOP_UA, Referer: 'https://www.tiktok.com/' }),
    };
  }

  private async tiktokFromTikwm(url: string): Promise<Media> {
    const r = await this.ok({
      url: `https://www.tikwm.com/api/?url=${encodeURIComponent(url)}&hd=1`,
      headers: { 'User-Agent': DESKTOP_UA },
    });
    const json = JSON.parse(r.body);
    if (json.code !== 0) throw new Error(json.msg || 'TikTok resolver rejected the link');
    let play: string = json.data?.hdplay || json.data?.play || '';
    if (!play) throw new Error('no video URL in response');
    if (play.startsWith('/')) play = 'https://www.tikwm.com' + play;
    return { site: 'TikTok', title: json.data.title ?? '', quality: '', video: stream(play) };
  }

  // ---------------------------------------------------------------- Facebook

  private async facebook(url: string): Promise<Media> {
    const { body } = await this.page(url);
    const title = (/<title>(.*?)<\/title>/.exec(body)?.[1] ?? '').replace('| Facebook', '').trim();
    const progressive = [...body.matchAll(/"progressive_url":"(.*?)".{0,200}?"quality":"(HD|SD)"/g)];
    const pick = progressive.find((m) => m[2] === 'HD') ?? progressive[0];
    if (pick) {
      const direct = unescapeJson(pick[1]);
      if (direct.startsWith('http')) return { site: 'Facebook', title, quality: pick[2], video: stream(direct) };
    }
    const keys = ['browser_native_hd_url', 'playable_url_quality_hd', 'hd_src', 'browser_native_sd_url', 'playable_url', 'sd_src'];
    for (const key of keys) {
      const m = new RegExp(`"${key}":"(.*?)"`).exec(body);
      const direct = m ? unescapeJson(m[1]) : '';
      if (direct.startsWith('http')) return { site: 'Facebook', title, quality: '', video: stream(direct) };
    }
    if (!(await this.http.isSignedIn('Facebook'))) {
      throw new NeedsSignIn("no public video found — if it's private, sign in to Facebook below and try again");
    }
    throw new Error('no downloadable video found — your account may not have access to it');
  }

  // --------------------------------------------------------------- Instagram

  private async instagram(url: string): Promise<Media> {
    const first = await this.page(url);
    const code = /\/(?:p|reel|reels|tv)\/([A-Za-z0-9_-]+)/;
    const shortcode = code.exec(parse(first.url).path)?.[1] ?? code.exec(parse(url).path)?.[1];
    const signedIn = await this.http.isSignedIn('Instagram');
    if (shortcode && signedIn) {
      try {
        const m = await this.instagramApi(shortcode);
        if (m) return m;
      } catch {
        // Fall through to the page.
      }
    }
    const fromPage = this.parseInstagram(first.body);
    if (fromPage) return fromPage;
    if (!shortcode) throw new Error("couldn't find a post ID in the link");
    const embed = await this.page(`https://www.instagram.com/p/${shortcode}/embed/captioned/`);
    const fromEmbed = this.parseInstagram(embed.body);
    if (fromEmbed) return fromEmbed;
    if (!signedIn) {
      throw new NeedsSignIn(
        "no public video found — if it's private (or Instagram is blocking logged-out downloads), sign in to Instagram below and try again"
      );
    }
    throw new Error("no downloadable video found — the post may be a photo, or your account can't see it");
  }

  private async instagramApi(shortcode: string): Promise<Media | null> {
    // Shortcodes are the media ID in base 64; private posts append extra characters.
    const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_';
    let id = BigInt(0);
    for (const c of shortcode.slice(0, 11)) {
      const v = alphabet.indexOf(c);
      if (v < 0) return null;
      id = id * BigInt(64) + BigInt(v);
    }
    const headers: Record<string, string> = {
      'User-Agent': DESKTOP_UA,
      'X-IG-App-ID': '936619743392459',
      'X-Requested-With': 'XMLHttpRequest',
      Referer: `https://www.instagram.com/p/${shortcode}/`,
    };
    const csrf = await this.http.cookieValue('Instagram', 'csrftoken');
    if (csrf) headers['X-CSRFToken'] = csrf;
    const r = await this.ok({ url: `https://www.instagram.com/api/v1/media/${id}/info/`, headers });
    const item = JSON.parse(r.body)?.items?.[0];
    if (!item) return null;
    const withVideo = item.video_versions ? item : (item.carousel_media ?? []).find((c: any) => c?.video_versions);
    let best: string | null = null;
    let bestArea = -1;
    for (const v of withVideo?.video_versions ?? []) {
      const area = (v.width ?? 0) * (v.height ?? 0);
      if (v.url && area > bestArea) {
        best = v.url;
        bestArea = area;
      }
    }
    if (!best) return null;
    return { site: 'Instagram', title: (item.caption?.text ?? '').slice(0, 120), quality: '', video: stream(best) };
  }

  private parseInstagram(html: string): Media | null {
    // Quotes around video_url may arrive backslash-escaped; unescape twice for the double layer.
    for (const p of [/\\?"video_url\\?":\\?"(.*?)\\*"/, /property="og:video" content="(.*?)"/]) {
      const m = p.exec(html);
      if (!m) continue;
      const direct = unescapeJson(unescapeJson(m[1])).replace(/&amp;/g, '&');
      if (direct.startsWith('http')) {
        const title = (/<title>([\s\S]*?)<\/title>/.exec(html)?.[1] ?? '').replace(/\s*[•|].*Instagram.*$/, '').trim();
        return { site: 'Instagram', title, quality: '', video: stream(direct) };
      }
    }
    return null;
  }

  // ----------------------------------------------------------------- YouTube

  private async youtube(url: string): Promise<Media> {
    const id = youtubeId(url);
    if (!id) throw new Error("couldn't find a video ID in the link");
    // InnerTube's VISIONOS client still returns plain, un-ciphered URLs.
    const ua =
      'Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15';
    const visitor = await this.visitorData();
    const client: Record<string, string> = {
      clientName: 'VISIONOS',
      clientVersion: '1.02',
      deviceMake: 'Apple',
      deviceModel: 'RealityDevice17,1',
      osName: 'visionOS',
      osVersion: '26.5.23O471',
      hl: 'en',
      gl: 'US',
    };
    const headers: Record<string, string> = {
      'Content-Type': 'application/json',
      'User-Agent': ua,
      'X-YouTube-Client-Name': '101',
      'X-YouTube-Client-Version': '1.02',
    };
    if (visitor) {
      client.visitorData = visitor;
      headers['X-Goog-Visitor-Id'] = visitor;
    }
    const r = await this.http.send({
      url: 'https://www.youtube.com/youtubei/v1/player',
      method: 'POST',
      headers,
      body: JSON.stringify({ context: { client }, videoId: id, contentCheckOk: true, racyCheckOk: true }),
    });
    if (r.status < 200 || r.status > 299) throw new Error(`player API returned HTTP ${r.status}`);
    const player = JSON.parse(r.body);
    const state = player.playabilityStatus?.status ?? '';
    if (state !== 'OK') throw new Error(player.playabilityStatus?.reason || `YouTube won't serve this video (${state})`);
    const formats: any[] = player.streamingData?.adaptiveFormats;
    if (!formats) throw new Error('no streams in the response');
    let v: any = null;
    let a: any = null;
    for (const f of formats) {
      if (!f?.url) continue;
      const mime: string = f.mimeType ?? '';
      const rate = f.bitrate ?? 0;
      // H.264 + AAC go into an MP4 without re-encoding and save to Photos.
      if (mime.startsWith('video/mp4') && mime.includes('avc1')) {
        const h = f.height ?? 0;
        const better = !v || h > v.height || (h === v.height && rate > (v.bitrate ?? 0));
        if (h >= 1 && h <= 1080 && better) v = f;
      } else if (mime.startsWith('audio/mp4') && mime.includes('mp4a')) {
        if (!a || rate > (a.bitrate ?? 0)) a = f;
      }
    }
    if (!v) throw new Error('no H.264 video stream at or below 1080p');
    if (!a) throw new Error('no AAC audio stream');
    const s = (f: any) => stream(f.url, { 'User-Agent': ua }, 'query', Number(f.contentLength) || 0);
    return {
      site: 'YouTube',
      title: player.videoDetails?.title ?? '',
      quality: v.qualityLabel || `${v.height}p`,
      video: s(v),
      audio: s(a),
    };
  }

  private async visitorData(): Promise<string | null> {
    if (this.visitor) return this.visitor;
    try {
      const r = await this.http.send({
        url: 'https://www.youtube.com/',
        headers: { 'User-Agent': DESKTOP_UA, 'Accept-Language': 'en-US,en;q=0.9' },
      });
      const m = /"visitorData":"(.*?)"/.exec(r.body);
      this.visitor = m ? unescapeJson(m[1]) || null : null;
      return this.visitor;
    } catch {
      return null; // The player call is still worth attempting without one.
    }
  }

  // ------------------------------------------------------------------ Reddit

  private async reddit(url: string): Promise<Media> {
    let postId = redditPostId(url);
    if (!postId) {
      // Share links redirect; the ID is wherever the chain ends, whatever its status.
      const landed = await this.http.send({ url, headers: { 'User-Agent': REDDIT_UA, Accept: 'text/html' } });
      postId = redditPostId(landed.url);
    }
    if (!postId) throw new Error("couldn't find a Reddit post in the link");
    const signedIn = await this.http.isSignedIn('Reddit');
    let last: unknown = null;
    for (const host of ['www.reddit.com', 'old.reddit.com']) {
      try {
        const r = await this.ok({
          url: `https://${host}/comments/${postId}.json?raw_json=1`,
          headers: { 'User-Agent': signedIn ? MOBILE_UA : REDDIT_UA, Accept: 'application/json' },
        });
        let post = JSON.parse(r.body)[0].data.children[0].data;
        if (post.crosspost_parent_list?.[0]) post = post.crosspost_parent_list[0];
        return await this.redditMedia(post);
      } catch (e) {
        if (e instanceof NeedsSignIn) throw e;
        last = e;
      }
    }
    if (!signedIn) {
      throw new NeedsSignIn(
        `Reddit wouldn't show this post (${errorText(last)}) — it may be 18+ or Reddit is blocking logged-out downloads. Sign in to Reddit below and try again`
      );
    }
    throw new Error(errorText(last));
  }

  private async redditMedia(post: any): Promise<Media> {
    const rv = post.secure_media?.reddit_video ?? post.media?.reddit_video ?? post.preview?.reddit_video_preview;
    if (!rv) {
      const dest: string = post.url_overridden_by_dest || post.url || '';
      const site = siteOf(dest);
      if (site && site !== 'Reddit') return this.resolve(dest);
      throw new Error('this Reddit post has no video');
    }
    const file = String(rv.fallback_url ?? '').split('?')[0];
    if (!file) throw new Error("Reddit didn't list a video file");
    const headers = { 'User-Agent': REDDIT_UA };
    const audioUrl = rv.has_audio !== false && !rv.is_gif ? await this.redditAudio(rv, file) : null;
    return {
      site: 'Reddit',
      title: post.title ?? '',
      quality: rv.height ? `${rv.height}p` : '',
      video: stream(file, headers),
      audio: audioUrl ? stream(audioUrl, headers) : undefined,
    };
  }

  private async redditAudio(rv: any, videoUrl: string): Promise<string | null> {
    const base = videoUrl.slice(0, videoUrl.lastIndexOf('/') + 1);
    if (rv.dash_url) {
      try {
        const mpd = (await this.ok({ url: rv.dash_url, headers: { 'User-Agent': REDDIT_UA } })).body;
        const names = [...mpd.matchAll(/<BaseURL>(.*?)<\/BaseURL>/g)].map((m) => m[1]).filter((n) => /audio/i.test(n));
        const rate = (n: string) => Number(/\d+/.exec(n)?.[0] ?? 0);
        names.sort((x, y) => rate(y) - rate(x));
        if (names[0]) return names[0].startsWith('http') ? names[0] : base + names[0];
      } catch {
        // Try the known names instead.
      }
    }
    for (const name of ['DASH_AUDIO_128.mp4', 'DASH_AUDIO_64.mp4', 'DASH_audio.mp4', 'audio']) {
      try {
        await this.ok({ url: base + name, method: 'HEAD', headers: { 'User-Agent': REDDIT_UA } });
        return base + name;
      } catch {
        // Next name.
      }
    }
    return null; // Some Reddit videos really are silent.
  }

  // ---------------------------------------------------------------- Snapchat

  private async snapchat(url: string): Promise<Media> {
    const { body } = await this.page(url, MOBILE_UA);
    const title = (/<meta property="og:title" content="(.*?)"/.exec(body)?.[1] ?? '')
      .replace(/&#x27;/g, "'")
      .replace(/&amp;/g, '&');
    const patterns = [
      /"contentUrl":"(https?:[^"]+)"/,
      /"mediaUrl":"(https?:[^"]+)"/,
      /property="og:video" content="(https?:[^"]+)"/,
    ];
    for (const p of patterns) {
      const m = p.exec(body);
      if (!m) continue;
      const direct = unescapeJson(m[1]).replace(/&amp;/g, '&');
      if (direct.startsWith('http')) {
        return { site: 'Snapchat', title, quality: '', video: stream(direct, { 'User-Agent': MOBILE_UA }) };
      }
    }
    throw new Error('no public video found — only public Spotlight videos and public stories can be downloaded');
  }
}

export function youtubeId(url: string): string | null {
  const { host, path, query } = parse(url);
  if (host === 'youtu.be' || host.endsWith('.youtu.be')) return path.replace(/^\/+/, '').split('/')[0] || null;
  const v = /(?:^|&)v=([^&]+)/.exec(query)?.[1];
  if (v) return v;
  return /\/(?:shorts|embed|live|v)\/([A-Za-z0-9_-]{6,})/.exec(path)?.[1] ?? null;
}

export function redditPostId(url: string): string | null {
  const m = /\/comments\/([a-z0-9]+)/.exec(url);
  if (m) return m[1];
  const { host, path } = parse(url);
  const id = path.replace(/^\/+|\/+$/g, '');
  return host === 'redd.it' && /^[a-z0-9]+$/.test(id) ? id : null;
}
