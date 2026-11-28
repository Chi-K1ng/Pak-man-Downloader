import { useEffect, useRef, useState } from 'react';
import { View } from 'react-native';
import Svg, { Circle, Line, Path } from 'react-native-svg';
import { colors } from './theme';

const H = 64;
const PAD = 3;
const R = H * 0.3;
const SPACING = 26;

/**
 * The progress bar: a chomper runs along a neon maze lane and eats the dots.
 * `progress` is 0..1; negative means "working, amount unknown", where it chomps in place.
 */
export function Chomper({ progress }: { progress: number }) {
  const [width, setWidth] = useState(0);
  const [frame, setFrame] = useState({ shown: 0, mouth: 0 });
  const target = useRef(progress);
  target.current = progress;

  useEffect(() => {
    let id = 0;
    let shown = 0;
    const tick = (t: number) => {
      const goal = target.current;
      if (goal >= 0) {
        if (goal < shown) shown = goal; // a new download starts back at the left
        shown += (goal - shown) * 0.18;
        if (Math.abs(goal - shown) < 0.002) shown = goal;
      }
      const phase = (t % 260) / 130;
      setFrame({ shown, mouth: phase < 1 ? phase : 2 - phase });
      id = requestAnimationFrame(tick);
    };
    id = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(id);
  }, []);

  const startX = R + PAD;
  const endX = Math.max(startX, width - R - PAD);
  const x = startX + (endX - startX) * frame.shown;
  const cy = H / 2;
  const a = ((4 + 42 * frame.mouth) * Math.PI) / 180;
  const dx = R * Math.cos(a);
  const dy = R * Math.sin(a);
  const count = Math.max(1, Math.floor((endX - startX - SPACING) / SPACING));
  const dots = Array.from({ length: count + 1 }, (_, i) => startX + SPACING * (i + 1)).filter((d) => d <= endX);

  return (
    <View style={{ height: H, marginTop: 22 }} onLayout={(e) => setWidth(e.nativeEvent.layout.width)}>
      {width > 0 && (
        <Svg width={width} height={H}>
          <Line x1={PAD} y1={PAD} x2={width - PAD} y2={PAD} stroke={colors.maze} strokeWidth={3} strokeLinecap="round" />
          <Line x1={PAD} y1={H - PAD} x2={width - PAD} y2={H - PAD} stroke={colors.maze} strokeWidth={3} strokeLinecap="round" />
          {dots.map((d, i) =>
            d <= x + R * 0.2 ? null : (
              <Circle key={i} cx={d} cy={cy} r={i === dots.length - 1 ? 7 : 3.2} fill={colors.dot} />
            )
          )}
          <Path d={`M${x},${cy} L${x + dx},${cy + dy} A${R},${R} 0 1,1 ${x + dx},${cy - dy} Z`} fill={colors.accent} />
          <Circle cx={x + R * 0.12} cy={cy - R * 0.5} r={R * 0.13} fill={colors.bg} />
        </Svg>
      )}
    </View>
  );
}
