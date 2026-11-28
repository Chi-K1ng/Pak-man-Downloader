import { useEffect, useRef } from 'react';
import { Modal, SafeAreaView, StyleSheet, Text, View } from 'react-native';
import { WebView } from 'react-native-webview';
import { http } from './native';
import { MOBILE_UA, type AccountSite } from './resolvers';
import { colors, mono } from './theme';
import { Key } from './Key';

const loginUrl: Record<AccountSite, string> = {
  Facebook: 'https://m.facebook.com/login/',
  Instagram: 'https://www.instagram.com/accounts/login/',
  Reddit: 'https://old.reddit.com/login',
};

/**
 * Shows the site's own login page. Sign-in is detected by polling for the session
 * cookie, because these pages log in over XHR and may never load another page.
 */
export function Login({ site, onClose }: { site: AccountSite; onClose: (signedIn: boolean) => void }) {
  const finish = useRef(onClose);
  finish.current = onClose;

  useEffect(() => {
    let live = true;
    const timer = setInterval(async () => {
      if ((await http.isSignedIn(site)) && live) {
        live = false;
        finish.current(true);
      }
    }, 1000);
    return () => {
      live = false;
      clearInterval(timer);
    };
  }, [site]);

  return (
    <Modal animationType="slide" onRequestClose={() => onClose(false)}>
      <SafeAreaView style={styles.root}>
        <View style={styles.bar}>
          <Text style={styles.note}>Sign in to {site}. Pak-man never sees your password.</Text>
          <Key label="Done" primary style={styles.done} onPress={async () => onClose(await http.isSignedIn(site))} />
        </View>
        <WebView
          source={{ uri: loginUrl[site] }}
          userAgent={MOBILE_UA}
          sharedCookiesEnabled
          allowsBackForwardNavigationGestures
          style={styles.web}
        />
      </SafeAreaView>
    </Modal>
  );
}

const styles = StyleSheet.create({
  root: { flex: 1, backgroundColor: colors.surface },
  bar: { flexDirection: 'row', alignItems: 'center', paddingHorizontal: 16, paddingVertical: 8 },
  note: { flex: 1, color: colors.textDim, fontFamily: mono, fontSize: 12 },
  done: { height: 44, width: 90 },
  web: { flex: 1, backgroundColor: '#fff' },
});
