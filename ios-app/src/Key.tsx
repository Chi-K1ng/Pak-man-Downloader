import { Pressable, StyleSheet, Text, type StyleProp, type ViewStyle } from 'react-native';
import { colors, mono } from './theme';

/** A raised arcade key that sinks when pressed. */
export function Key({ label, onPress, primary = false, disabled = false, style }: {
  label: string;
  onPress: () => void;
  primary?: boolean;
  disabled?: boolean;
  style?: StyleProp<ViewStyle>;
}) {
  return (
    <Pressable
      accessibilityRole="button"
      disabled={disabled}
      onPress={onPress}
      style={({ pressed }) => [
        styles.key,
        primary ? styles.primary : styles.plain,
        pressed && styles.pressed,
        disabled && styles.disabled,
        style,
      ]}
    >
      <Text style={[styles.text, primary && styles.primaryText]} numberOfLines={1}>{label}</Text>
    </Pressable>
  );
}

const styles = StyleSheet.create({
  key: { height: 58, borderRadius: 14, alignItems: 'center', justifyContent: 'center', borderBottomWidth: 6 },
  plain: { backgroundColor: colors.surfaceRaised, borderColor: colors.border },
  primary: { backgroundColor: colors.accent, borderColor: colors.accentShade },
  pressed: { borderBottomWidth: 1, transform: [{ translateY: 4 }] },
  disabled: { opacity: 0.5 },
  text: { color: colors.text, fontFamily: mono, fontWeight: 'bold', fontSize: 14 },
  primaryText: { color: colors.onAccent, fontSize: 16 },
});
