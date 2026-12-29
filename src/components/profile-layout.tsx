import { useEffect, useState, type ReactNode } from 'react';
import { ScrollView, StyleSheet, Text, View } from 'react-native';
import Svg, { Circle, Path, Rect } from 'react-native-svg';

import { InteractionPressable as Pressable } from '@/components/interaction-pressable';
import { Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';

export type ProfileActionIcon = 'message' | 'delete' | 'members' | 'invite' | 'leave' | 'block' | 'search' | 'share' | 'clear';

export function ProfileActionRow({ items }: {
  items: Array<{
    key: string;
    label: string;
    icon: ProfileActionIcon;
    onPress: () => void;
    onPressIn?: () => void;
    disabled?: boolean;
    destructive?: boolean;
  }>;
}) {
  const theme = useTheme();
  return <View style={styles.actionRow}>
    {items.map((item) => {
      const color = item.destructive ? theme.danger : theme.tint;
      return <Pressable key={item.key} accessibilityRole="button" accessibilityLabel={item.label}
        accessibilityState={{ disabled: item.disabled }} disabled={item.disabled}
        onPressIn={item.onPressIn} onPress={item.onPress} style={({ pressed }) => [styles.action, { opacity: item.disabled ? 0.42 : pressed ? 0.65 : 1 }]}>
        <View style={[styles.actionIcon, { backgroundColor: item.destructive ? `${theme.danger}12` : theme.tintMuted }]}>
          <ProfileGlyph name={item.icon} color={color} size={21} />
        </View>
        <Text numberOfLines={1} style={[styles.actionLabel, { color: item.destructive ? theme.danger : theme.textSecondary }]}>{item.label}</Text>
      </Pressable>;
    })}
  </View>;
}

export function ProfileTabs({ tabs, value, onChange }: {
  tabs: Array<{ key: string; label: string }>;
  value: string;
  onChange: (key: string) => void;
}) {
  const theme = useTheme();
  return <ScrollView horizontal showsHorizontalScrollIndicator={false} style={[styles.tabs, { backgroundColor: theme.backgroundElement }]}>
    {tabs.map((tab) => {
      const selected = tab.key === value;
      return <Pressable key={tab.key} accessibilityRole="tab" accessibilityState={{ selected }}
        onPress={() => onChange(tab.key)} style={[styles.tab, selected && { backgroundColor: theme.backgroundSelected }]}>
        <Text numberOfLines={1} style={[styles.tabLabel, { color: selected ? theme.text : theme.textSecondary }]}>{tab.label}</Text>
      </Pressable>;
    })}
  </ScrollView>;
}

/** Lazily mount a profile tab the first time it is selected, then keep it alive. */
export function ProfileTabPanel({ active, children }: { active: boolean; children: ReactNode }) {
  const [visited, setVisited] = useState(active);
  useEffect(() => {
    if (active && !visited) setVisited(true);
  }, [active, visited]);

  if (!visited && !active) return null;
  return <View
    collapsable={false}
    pointerEvents={active ? 'auto' : 'none'}
    accessibilityElementsHidden={!active}
    importantForAccessibility={active ? 'auto' : 'no-hide-descendants'}
    style={[styles.profileTabPanel, !active && styles.profileTabPanelHidden]}>
    {children}
  </View>;
}

export function ProfileInfoCard({ children }: { children: ReactNode }) {
  const theme = useTheme();
  return <View style={[styles.infoCard, { backgroundColor: theme.backgroundElement, borderColor: theme.border }]}>{children}</View>;
}

export function ProfileInfoRow({ label, children }: { label: string; children: ReactNode }) {
  const theme = useTheme();
  return <View style={styles.infoRow}>
    <Text style={[styles.infoLabel, { color: theme.textSecondary }]}>{label}</Text>
    <View style={styles.infoValue}>{children}</View>
  </View>;
}

export function ProfileSectionTitle({ children }: { children: string }) {
  const theme = useTheme();
  return <Text style={[styles.sectionTitle, { color: theme.textSecondary }]}>{children}</Text>;
}

export function ProfileGlyph({ name, color, size = 21 }: { name: ProfileActionIcon | 'photo' | 'media' | 'file' | 'group'; color: string; size?: number }) {
  return <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
    {name === 'message' ? <Path d="M4 5.5h16v11H9l-5 3v-14Z" stroke={color} strokeWidth={1.8} strokeLinejoin="round" /> : null}
    {name === 'delete' ? <><Path d="M4.5 7h15M9 7V4.8h6V7m2.5 0-.8 12H7.3L6.5 7m3 3.2v5.5m5-5.5v5.5" stroke={color} strokeWidth={1.7} strokeLinecap="round" strokeLinejoin="round" /></> : null}
    {name === 'members' || name === 'group' ? <><Circle cx="12" cy="7.5" r="2.7" stroke={color} strokeWidth={1.7} /><Path d="M5.2 19c.3-3.5 2.5-5.5 6.8-5.5s6.5 2 6.8 5.5" stroke={color} strokeWidth={1.7} strokeLinecap="round" /><Path d="M4.8 9.5a2 2 0 1 0 0-4M19.2 9.5a2 2 0 1 1 0-4M3.2 17c.2-1.8 1.1-2.8 2.8-3.1m14.8 3.1c-.2-1.8-1.1-2.8-2.8-3.1" stroke={color} strokeWidth={1.5} strokeLinecap="round" /></> : null}
    {name === 'invite' ? <><Circle cx="9" cy="8" r="3" stroke={color} strokeWidth={1.7} /><Path d="M3.8 19c.3-3.4 2-5.2 5.2-5.2 1.5 0 2.7.4 3.6 1.3M18 12v8m-4-4h8" stroke={color} strokeWidth={1.7} strokeLinecap="round" strokeLinejoin="round" /></> : null}
    {name === 'leave' ? <><Path d="M13 4h5a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2h-5M10 8l4 4-4 4m4-4H3" stroke={color} strokeWidth={1.7} strokeLinecap="round" strokeLinejoin="round" /></> : null}
    {name === 'block' ? <><Circle cx="12" cy="12" r="8.5" stroke={color} strokeWidth={1.7} /><Path d="m6 6 12 12" stroke={color} strokeWidth={1.7} strokeLinecap="round" /></> : null}
    {name === 'search' ? <><Circle cx="10.8" cy="10.8" r="6.6" stroke={color} strokeWidth={1.8} /><Path d="m16 16 4.2 4.2" stroke={color} strokeWidth={1.8} strokeLinecap="round" /></> : null}
    {name === 'share' ? <><Path d="M12 15V4m0 0L8 8m4-4 4 4" stroke={color} strokeWidth={1.8} strokeLinecap="round" strokeLinejoin="round" /><Path d="M5 12v6a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2v-6" stroke={color} strokeWidth={1.8} strokeLinecap="round" /></> : null}
    {name === 'clear' ? <><Path d="M4 7h16M9 7V4h6v3m3 0-.8 13H6.8L6 7m3 4v5m6-5v5" stroke={color} strokeWidth={1.7} strokeLinecap="round" strokeLinejoin="round" /></> : null}
    {name === 'photo' ? <><Rect x="3" y="4" width="18" height="16" rx="2" stroke={color} strokeWidth={1.7} /><Circle cx="8.5" cy="9" r="1.5" fill={color} /><Path d="m4 17 5-4 3 2 4-5 4 4" stroke={color} strokeWidth={1.7} strokeLinecap="round" strokeLinejoin="round" /></> : null}
    {name === 'media' ? <><Rect x="3" y="5" width="18" height="14" rx="2" stroke={color} strokeWidth={1.7} /><Path d="m10 9 5 3-5 3V9Z" fill={color} /></> : null}
    {name === 'file' ? <><Path d="M6 3.8h8l4 4V20H6V3.8Z" stroke={color} strokeWidth={1.7} strokeLinejoin="round" /><Path d="M14 4v4h4M9 12h6m-6 3h6" stroke={color} strokeWidth={1.6} strokeLinecap="round" /></> : null}
  </Svg>;
}

const styles = StyleSheet.create({
  actionRow: { alignSelf: 'stretch', flexDirection: 'row', justifyContent: 'space-evenly', alignItems: 'flex-start', gap: Spacing.one, paddingVertical: Spacing.one },
  action: { flex: 1, minWidth: 0, alignItems: 'center', gap: 6, paddingVertical: 4 },
  actionIcon: { width: 46, height: 46, borderRadius: 23, alignItems: 'center', justifyContent: 'center' },
  actionLabel: { maxWidth: '100%', fontSize: 12, fontWeight: '600' },
  tabs: { alignSelf: 'stretch', flexGrow: 0, borderRadius: 13, padding: 4 },
  profileTabPanel: { alignSelf: 'stretch' },
  profileTabPanelHidden: { position: 'absolute', top: 0, left: 0, right: 0, opacity: 0 },
  tab: { minHeight: 38, minWidth: 82, alignItems: 'center', justifyContent: 'center', paddingHorizontal: 12, borderRadius: 10 },
  tabLabel: { fontSize: 13, fontWeight: '600' },
  infoCard: { alignSelf: 'stretch', borderRadius: 16, borderWidth: StyleSheet.hairlineWidth, paddingHorizontal: Spacing.three, paddingVertical: Spacing.two, gap: Spacing.two },
  infoRow: { flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', gap: Spacing.three, minHeight: 28 },
  infoLabel: { fontSize: 13, fontWeight: '500' },
  infoValue: { flex: 1, minWidth: 0, alignItems: 'flex-end' },
  sectionTitle: { alignSelf: 'stretch', marginTop: Spacing.one, fontSize: 12, fontWeight: '700', letterSpacing: 0.35, textTransform: 'uppercase' },
});
