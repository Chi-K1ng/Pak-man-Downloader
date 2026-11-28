import { requireNativeModule, type EventSubscription } from 'expo';
import type { AccountSite, Http, Media } from './resolvers';

interface Progress { percent: number; note: string }
interface PakmanNative {
  request(o: object): Promise<{ status: number; url: string; body: string; error?: string }>;
  isSignedIn(site: string): Promise<boolean>;
  cookieValue(site: string, name: string): Promise<string | null>;
  signOut(site: string): Promise<void>;
  download(o: object): Promise<{ where?: string; error?: string; cancelled?: boolean }>;
  cancel(): void;
  addListener(event: 'onProgress', fn: (p: Progress) => void): EventSubscription;
}

const native = requireNativeModule<PakmanNative>('PakmanNative');

export const http: Http = {
  async send(req) {
    const r = await native.request(req);
    if (r.error) throw new Error(r.error);
    return r;
  },
  isSignedIn: (site) => native.isSignedIn(site),
  cookieValue: (site, name) => native.cookieValue(site, name),
};

export const signOut = (site: AccountSite) => native.signOut(site);
export const cancelDownload = () => native.cancel();

function stamp(): string {
  const d = new Date();
  const p = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}_${p(d.getHours())}${p(d.getMinutes())}${p(d.getSeconds())}`;
}

/** Downloads and saves the video; resolves with where it was saved. */
export async function download(media: Media, onProgress: (p: Progress) => void): Promise<string> {
  const sub = native.addListener('onProgress', onProgress);
  try {
    const r = await native.download({
      label: [media.site, media.quality].filter(Boolean).join(' '),
      fileName: `PakMan_${media.site}_${stamp()}.mp4`,
      video: media.video,
      ...(media.audio ? { audio: media.audio } : {}),
    });
    if (r.cancelled) throw new Error('Download cancelled');
    if (r.error) throw new Error(`Download failed: ${r.error}`);
    return r.where ?? 'Photos';
  } finally {
    sub.remove();
  }
}
