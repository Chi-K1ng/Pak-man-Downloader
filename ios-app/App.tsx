import * as Clipboard from 'expo-clipboard';
import * as Linking from 'expo-linking';
import { StatusBar } from 'expo-status-bar';
import { useCallback, useEffect, useRef, useState } from 'react';
import { Keyboard, KeyboardAvoidingView, SafeAreaView, ScrollView, StyleSheet, Text, TextInput, View } from 'react-native';
import { Chomper } from './src/Chomper';
import { Key } from './src/Key';
import { Login } from './src/Login';
import { cancelDownload, download, http, signOut } from './src/native';
import { extractUrl, Resolver, siteOf, type AccountSite } from './src/resolvers';
import { colors, mono } from './src/theme';

const resolver = new Resolver(http);
const accounts: AccountSite[] = ['Facebook', 'Instagram', 'Reddit'];
type Tone = 'plain' | 'error' | 'success';

export default function App() {
  const [link, setLink] = useState('');
  const [status, setStatus] = useState<{ text: string; tone: Tone }>({ text: '', tone: 'plain' });
  const [title, setTitle] = useState('');
  const [progress, setProgress] = useState<number | null>(null); // null hides the chomper
  const [busy, setBusy] = useState(false);
  const [downloading, setDownloading] = useState(false);
  const [signedIn, setSignedIn] = useState<Partial<Record<AccountSite, boolean>>>({});
  const [login, setLogin] = useState<AccountSite | null>(null);
  const queue = useRef<string[]>([]);
  const running = useRef(false);

  const refreshAccounts = useCallback(async () => {
    const pairs = await Promise.all(accounts.map(async (a) => [a, await http.isSignedIn(a)] as const));
    setSignedIn(Object.fromEntries(pairs));
  }, []);

  const runOne = useCallback(async (url: string) => {
    setTitle('');
    setProgress(-1);
    setStatus({ text: `Finding the ${siteOf(url)} video…`, tone: 'plain' });
    let stage = "Couldn't get the video: ";
    try {
      const media = await resolver.resolve(url);
      stage = '';
      setTitle(media.title);
      setDownloading(true);
      const where = await download(media, (p) => {
        setProgress(p.percent >= 0 ? p.percent / 100 : -1);
        setStatus({ text: p.note, tone: 'plain' });
      });
      setProgress(1);
      setStatus({ text: `CHOMPED! Saved to ${where}`, tone: 'success' });
    } catch (e) {
      setProgress(null);
      setStatus({ text: stage + (e instanceof Error ? e.message : String(e)), tone: 'error' });
    } finally {
      setDownloading(false);
    }
  }, []);

  /** Links run one at a time; one shared mid-download waits its turn. */
  const start = useCallback(
    async (text: string) => {
      Keyboard.dismiss();
      const url = extractUrl(text.trim());
      const site = url && siteOf(url);
      if (!url || !site) {
        if (running.current) return;
        setStatus({
          text: url
            ? 'Pak-man eats TikTok, Facebook, Instagram, YouTube, Reddit and Snapchat links.'
            : 'Paste a video link first.',
          tone: 'error',
        });
        return;
      }
      queue.current.push(url);
      if (running.current) return;
      running.current = true;
      setBusy(true);
      try {
        for (let next = queue.current.shift(); next; next = queue.current.shift()) await runOne(next);
      } finally {
        running.current = false;
        setBusy(false);
      }
    },
    [runOne]
  );

  useEffect(() => {
    refreshAccounts();
    const handle = (url: string) => {
      setLink(url);
      start(url);
    };
    // pakman://share?url=… is how the Share button hands a link over.
    const open = (incoming: string | null) => {
      const shared = incoming ? /^pakman:\/\/share\/?\?url=(.+)$/.exec(incoming)?.[1] : null;
      if (!shared) return;
      let url: string;
      try {
        url = decodeURIComponent(shared);
      } catch {
        return;
      }
      handle(url);
    };
    Linking.getInitialURL().then(open);
    const sub = Linking.addEventListener('url', (e) => open(e.url));
    // Set only in the CI simulator build, to exercise a whole download unattended.
    if (process.env.EXPO_PUBLIC_SMOKE_URL) handle(process.env.EXPO_PUBLIC_SMOKE_URL);
    return () => sub.remove();
  }, [refreshAccounts, start]);

  const paste = async () => {
    const text = (await Clipboard.getStringAsync()).trim();
    if (text) setLink(text);
  };
  const clear = () => {
    setLink('');
    if (busy) return;
    setStatus({ text: '', tone: 'plain' });
    setTitle('');
    setProgress(null);
  };
  const toggle = async (site: AccountSite) => {
    if (!signedIn[site]) {
      setLogin(site);
      return;
    }
    await signOut(site);
    refreshAccounts();
  };
  const toneColor = { plain: colors.textDim, error: colors.error, success: colors.success }[status.tone];

  return (
    <SafeAreaView style={styles.root}>
      <StatusBar style="light" />
      <KeyboardAvoidingView behavior="padding" style={styles.root}>
        <ScrollView contentContainerStyle={styles.page} keyboardShouldPersistTaps="handled">
          <View style={styles.titleBox} accessible accessibilityLabel="Pak-man Downloader">
            {[colors.titleDeep, colors.maze, colors.titleUpper, colors.accent].map((color, i) => (
              <Text
                key={color}
                allowFontScaling={false}
                style={[styles.title, { color }, i < 3 && { position: 'absolute', left: 6 - i * 2, top: 6 - i * 2 }]}
              >
                PAK-MAN
              </Text>
            ))}
          </View>
          <Text style={styles.sub}>DOWNLOADER</Text>
          <Text style={styles.tagline}>
            {'TikTok · Facebook · Instagram · YouTube · Reddit · Snapchat\nNo watermarks. Chomp chomp.'}
          </Text>

          <View style={styles.panel}>
            <Text style={styles.label}>INSERT LINK</Text>
            <TextInput
              style={styles.input}
              value={link}
              onChangeText={setLink}
              placeholder="Paste a video link"
              placeholderTextColor={colors.textDim}
              autoCapitalize="none"
              autoCorrect={false}
              keyboardType="url"
              returnKeyType="go"
              onSubmitEditing={() => start(link)}
            />
            <View style={styles.row}>
              <Key label="Paste" onPress={paste} style={styles.half} />
              <Key label="Clear" onPress={clear} style={styles.half} />
            </View>
            {downloading ? (
              <Key label="CANCEL" onPress={cancelDownload} style={styles.go} />
            ) : (
              <Key label="DOWNLOAD" primary disabled={busy} onPress={() => start(link)} style={styles.go} />
            )}
            {progress !== null && <Chomper progress={progress} />}
            {!!status.text && <Text style={[styles.status, { color: toneColor }]}>{status.text}</Text>}
            {!!title && (
              <Text style={styles.videoTitle} numberOfLines={3}>
                {title}
              </Text>
            )}
          </View>

          <View style={styles.panel}>
            <Text style={styles.label}>ACCOUNTS (PRIVATE + 18+ VIDEOS)</Text>
            {accounts.map((a) => (
              <View key={a} style={styles.account}>
                <Text style={[styles.accountText, signedIn[a] && { color: colors.success }]}>
                  {`${a}  ${signedIn[a] ? '● signed in' : '○ signed out'}`}
                </Text>
                <Key label={signedIn[a] ? 'Sign out' : 'Sign in'} onPress={() => toggle(a)} style={styles.accountKey} />
              </View>
            ))}
          </View>

          <Text style={styles.footer}>
            {'Videos are saved to Photos.\nKeep Pak-man open during long downloads.\nTip: share a link straight from any of those apps to Pak-man.\nSign-ins stay on this phone and only ever go back to the site you signed in to.'}
          </Text>
        </ScrollView>
      </KeyboardAvoidingView>
      {login && (
        <Login
          site={login}
          onClose={(ok) => {
            if (!running.current) {
              setStatus({ text: ok ? `Signed in to ${login}` : `Not signed in to ${login} yet`, tone: ok ? 'success' : 'plain' });
            }
            setLogin(null);
            refreshAccounts();
          }}
        />
      )}
    </SafeAreaView>
  );
}

const styles = StyleSheet.create({
  root: { flex: 1, backgroundColor: colors.bg },
  page: { padding: 22 },
  titleBox: { alignSelf: 'center', marginTop: 20, paddingRight: 8, paddingBottom: 6 },
  title: { fontFamily: mono, fontWeight: 'bold', fontSize: 50 },
  sub: { alignSelf: 'center', marginTop: 6, color: colors.mazeGlow, fontFamily: mono, fontWeight: 'bold', fontSize: 15, letterSpacing: 7 },
  tagline: { marginTop: 14, textAlign: 'center', color: colors.textDim, fontFamily: mono, fontSize: 12, lineHeight: 18 },
  panel: { marginTop: 22, padding: 22, borderRadius: 18, borderWidth: 2, borderColor: colors.bevel, backgroundColor: colors.surface },
  label: { color: colors.mazeGlow, fontFamily: mono, fontWeight: 'bold', fontSize: 11, letterSpacing: 1.5, marginBottom: 10 },
  input: {
    minHeight: 58,
    borderRadius: 14,
    borderWidth: 1,
    borderColor: colors.border,
    backgroundColor: colors.input,
    color: colors.text,
    fontFamily: mono,
    fontSize: 14,
    paddingHorizontal: 18,
  },
  row: { flexDirection: 'row', gap: 16, marginTop: 16 },
  half: { flex: 1 },
  go: { marginTop: 14, height: 66 },
  status: { marginTop: 14, fontFamily: mono, fontSize: 13 },
  videoTitle: { marginTop: 6, color: colors.text, fontSize: 13 },
  account: { flexDirection: 'row', alignItems: 'center', marginTop: 8 },
  accountText: { flex: 1, color: colors.textDim, fontFamily: mono, fontSize: 13 },
  accountKey: { width: 110, height: 50 },
  footer: { marginVertical: 24, color: colors.textDim, fontFamily: mono, fontSize: 11, lineHeight: 17 },
});
