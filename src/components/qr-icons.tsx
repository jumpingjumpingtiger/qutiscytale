import Svg, { Circle, Path, Rect } from 'react-native-svg';

type IconProps = {
  size?: number;
  color: string;
};

/** Single-person mark for peers, chats and contacts. */
export function PersonIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Circle cx={12} cy={8} r={3.2} fill={color} />
      <Path d="M5.5 20c.35-4.1 2.55-6.4 6.5-6.4s6.15 2.3 6.5 6.4H5.5Z" fill={color} />
    </Svg>
  );
}

/** Three-person mark for groups and group discovery rows. */
export function GroupIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Circle cx={12} cy={7.2} r={2.7} fill={color} />
      <Circle cx={5.6} cy={8.4} r={2.15} fill={color} opacity={0.82} />
      <Circle cx={18.4} cy={8.4} r={2.15} fill={color} opacity={0.82} />
      <Path
        d="M7.2 19.2c.2-3.2 1.7-5 4.8-5s4.6 1.8 4.8 5H7.2Zm-5.4-.2c.15-2.4 1.15-3.9 3.2-4.5-.05 1.1.1 2.5.45 4.7H1.8Zm15.2 0c.35-2.2.5-3.6.45-4.7 2.05.6 3.05 2.1 3.2 4.5h-3.65Z"
        fill={color}
      />
    </Svg>
  );
}

/** People waiting in a discovery queue / cohort. */
export function CohortIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Circle cx={6} cy={6} r={1.8} fill={color} />
      <Circle cx={12} cy={6} r={1.8} fill={color} opacity={0.8} />
      <Circle cx={18} cy={6} r={1.8} fill={color} opacity={0.6} />
      <Path d="M3.5 14.5c.2-2.2 1-3.4 2.5-3.4s2.3 1.2 2.5 3.4M9.5 14.5c.2-2.2 1-3.4 2.5-3.4s2.3 1.2 2.5 3.4M15.5 14.5c.2-2.2 1-3.4 2.5-3.4s2.3 1.2 2.5 3.4" stroke={color} strokeWidth={1.5} strokeLinecap="round" />
      <Path d="M4 19h16" stroke={color} strokeWidth={1.5} strokeLinecap="round" opacity={0.7} />
    </Svg>
  );
}

/** Small queue-step mark for the previous/current/next cohort slots. */
export function CohortSlotIcon({ size = 18, color, active = false }: IconProps & { active?: boolean }) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Circle cx={5} cy={7} r={1.8} fill={color} opacity={active ? 1 : 0.5} />
      <Circle cx={10} cy={7} r={1.8} fill={color} opacity={active ? 0.85 : 0.4} />
      <Path d="M3 15c.2-1.8.8-2.7 2-2.7s1.8.9 2 2.7M8 15c.2-1.8.8-2.7 2-2.7s1.8.9 2 2.7" stroke={color} strokeWidth={1.4} strokeLinecap="round" opacity={active ? 1 : 0.65} />
      <Path d="M15 12h6M18 9l3 3-3 3" stroke={color} strokeWidth={1.7} strokeLinecap="round" strokeLinejoin="round" opacity={active ? 1 : 0.65} />
    </Svg>
  );
}

/** Public plaza mark: an open globe with a small public discussion bubble. */
export function PlazaIcon({ size = 32, color }: IconProps) {
  return <Svg width={size} height={size} viewBox="0 0 32 32" fill="none">
    <Circle cx={16} cy={16} r={14} stroke={color} strokeWidth={1.8} />
    <Path d="M16 2.2C9.7 6.4 9.7 8.6 9.7 10.4M16 2.2C22.3 6.4 22.3 8.6 22.3 10.4M9.7 21.6C9.7 23.4 9.7 25.6 16 29.8M22.3 21.6C22.3 23.4 22.3 25.6 16 29.8M3 16h4.5M24.5 16H29M5 8.5h5.3M21.7 8.5H27M5 24.5h22" stroke={color} strokeWidth={1.25} opacity={0.7} />
    <Path d="M10 11.2h12a2.2 2.2 0 0 1 2.2 2.2v5.1a2.2 2.2 0 0 1-2.2 2.2h-5.1l-3.2 2.5v-2.5H10a2.2 2.2 0 0 1-2.2-2.2v-5.1a2.2 2.2 0 0 1 2.2-2.2Z" stroke={color} strokeWidth={1.5} strokeLinejoin="round" />
    <Circle cx={12.4} cy={16} r={0.9} fill={color} />
    <Circle cx={16} cy={16} r={0.9} fill={color} />
    <Circle cx={19.6} cy={16} r={0.9} fill={color} />
  </Svg>;
}

/** Anonymous plaza poster: a hooded, masked person rather than a personal avatar. */
export function PlazaAnonymousIcon({ size = 20, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Circle cx={12} cy={12} r={11} fill={color} opacity={0.12} />
      <Path d="M4.5 18.5c.35-5.1 2.8-8.1 7.5-8.1s7.15 3 7.5 8.1" stroke={color} strokeWidth={1.6} strokeLinecap="round" />
      <Path d="M6.1 10.8C6.4 6.7 8.4 4.5 12 4.5s5.6 2.2 5.9 6.3l-2.1 1.1H8.2l-2.1-1.1Z" fill={color} opacity={0.18} stroke={color} strokeWidth={1.5} strokeLinejoin="round" />
      <Path d="M7.2 11.2c1.2-.9 2.8-1.4 4.8-1.4s3.6.5 4.8 1.4l-.6 3.1c-1.2.9-2.6 1.3-4.2 1.3s-3-.4-4.2-1.3l-.6-3.1Z" fill={color} opacity={0.82} stroke={color} strokeWidth={1.15} strokeLinejoin="round" />
      <Path d="M9.4 11.4h.1M14.5 11.4h.1" stroke="#FFFFFF" strokeWidth={1.2} strokeLinecap="round" />
    </Svg>
  );
}

export function DefaultAvatarIcon({ size = 32, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 32 32" fill="none">
      <Circle cx={16} cy={16} r={16} fill={color} opacity={0.14} />
      <Circle cx={16} cy={12} r={5} fill={color} opacity={0.55} />
      <Path
        d="M6.5 26.5c1.8-4.2 5.2-6.5 9.5-6.5s7.7 2.3 9.5 6.5"
        stroke={color}
        strokeWidth={2.2}
        strokeLinecap="round"
        opacity={0.55}
      />
    </Svg>
  );
}

/** Compact identity / person mark for Me → Identity card title. */
export function IdentityIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Circle cx={12} cy={8.5} r={3.4} stroke={color} strokeWidth={1.8} />
      <Path
        d="M5.5 19.5c1.6-3.4 4.2-5 6.5-5s4.9 1.6 6.5 5"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
      />
    </Svg>
  );
}

/** Phone / install mark for Me → Install instance card title. */
export function InstallInstanceIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Rect x={7} y={2.5} width={10} height={19} rx={2} stroke={color} strokeWidth={1.8} />
      <Path d="M10 18.5h4" stroke={color} strokeWidth={1.8} strokeLinecap="round" />
    </Svg>
  );
}

/** Scan / viewfinder icon for camera QR entry points. */
export function ScanIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M7 3H4a1 1 0 0 0-1 1v3M17 3h3a1 1 0 0 1 1 1v3M7 21H4a1 1 0 0 1-1-1v-3M17 21h3a1 1 0 0 0 1-1v-3"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
      />
      <Path d="M3 12h18" stroke={color} strokeWidth={1.8} strokeLinecap="round" />
    </Svg>
  );
}

/** Magnifying glass for list search fields. */
export function SearchIcon({ size = 18, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Circle cx={11} cy={11} r={6.2} stroke={color} strokeWidth={1.8} />
      <Path d="M16 16.5L20 20.5" stroke={color} strokeWidth={1.8} strokeLinecap="round" />
    </Svg>
  );
}

/** Clear-search X, left of the query field. */
export function CloseIcon({ size = 18, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M7 7l10 10M17 7L7 17"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
      />
    </Svg>
  );
}

/** Green + for create / New actions (Groups header). */
export function PlusIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M12 5v14M5 12h14"
        stroke={color}
        strokeWidth={2.2}
        strokeLinecap="round"
      />
    </Svg>
  );
}

/** Compact QR glyph for “show my QR” actions. */
export function QrCodeIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Rect x={3} y={3} width={7} height={7} rx={1.2} stroke={color} strokeWidth={1.8} />
      <Rect x={14} y={3} width={7} height={7} rx={1.2} stroke={color} strokeWidth={1.8} />
      <Rect x={3} y={14} width={7} height={7} rx={1.2} stroke={color} strokeWidth={1.8} />
      <Path
        d="M14 14h3v3h-3v-3Zm4 0h3v2h-3v-2Zm-4 4h2v3h-2v-3Zm4 1h3v3h-3v-3Zm-1 2h1v1h-1v-1Z"
        fill={color}
      />
    </Svg>
  );
}

export function ChevronRightIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M9 6l6 6-6 6"
        stroke={color}
        strokeWidth={2}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </Svg>
  );
}

/** Settings category marks. */
export function PaletteIcon({ size = 22, color }: IconProps) {
  return <Svg width={size} height={size} viewBox="0 0 24 24" fill="none"><Path d="M12 3a9 9 0 1 0 0 18h1.2a2 2 0 0 0 1.4-3.4 1.7 1.7 0 0 1 1.2-2.9H18a3 3 0 0 0 3-3c0-4.8-4-8.7-9-8.7Z" stroke={color} strokeWidth={1.7}/><Circle cx={7.5} cy={10} r={1} fill={color}/><Circle cx={10} cy={6.8} r={1} fill={color}/><Circle cx={14} cy={6.8} r={1} fill={color}/><Circle cx={17} cy={9.5} r={1} fill={color}/></Svg>;
}
export function LanguageIcon({ size = 22, color }: IconProps) {
  return <Svg width={size} height={size} viewBox="0 0 24 24" fill="none"><Circle cx={12} cy={12} r={9} stroke={color} strokeWidth={1.7}/><Path d="M3.5 12h17M12 3c2.3 2.4 3.4 5.4 3.4 9S14.3 18.6 12 21c-2.3-2.4-3.4-5.4-3.4-9S9.7 5.4 12 3Z" stroke={color} strokeWidth={1.5}/></Svg>;
}
export function InfoIcon({ size = 22, color }: IconProps) {
  return <Svg width={size} height={size} viewBox="0 0 24 24" fill="none"><Circle cx={12} cy={12} r={9} stroke={color} strokeWidth={1.7}/><Circle cx={12} cy={8} r={1} fill={color}/><Path d="M12 11v5" stroke={color} strokeWidth={1.8} strokeLinecap="round"/></Svg>;
}
export function ShieldIcon({ size = 22, color }: IconProps) {
  return <Svg width={size} height={size} viewBox="0 0 24 24" fill="none"><Path d="M12 3 20 6v5.2c0 5-3.4 8.1-8 9.8-4.6-1.7-8-4.8-8-9.8V6l8-3Z" stroke={color} strokeWidth={1.7} strokeLinejoin="round"/><Path d="m9 12 2 2 4-4" stroke={color} strokeWidth={1.7} strokeLinecap="round" strokeLinejoin="round"/></Svg>;
}
export function CodeIcon({ size = 22, color }: IconProps) {
  return <Svg width={size} height={size} viewBox="0 0 24 24" fill="none"><Path d="m8 8-4 4 4 4m8-8 4 4-4 4m-2-11-4 14" stroke={color} strokeWidth={1.8} strokeLinecap="round" strokeLinejoin="round"/></Svg>;
}

export function ChevronLeftIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M15 6l-6 6 6 6"
        stroke={color}
        strokeWidth={2}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </Svg>
  );
}

export function ChevronDownIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M6 9l6 6 6-6"
        stroke={color}
        strokeWidth={2}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </Svg>
  );
}

export function ShareIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M12 4v11M8 8l4-4 4 4"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
      <Path
        d="M5 14v5a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-5"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
      />
    </Svg>
  );
}

/** Open in external app (box with arrow). */
export function OpenExternalIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M14 4h6v6M10 14L20 4M15 9h-5a2 2 0 0 0-2 2v8a2 2 0 0 0 2 2h8a2 2 0 0 0 2-2v-5"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </Svg>
  );
}

/** Save to public storage / Downloads. */
export function SaveToDeviceIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M12 4v10M8.5 10.5 12 14l3.5-3.5"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
      <Path
        d="M5 18h14"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
      />
      <Path
        d="M6 20h12a1 1 0 0 0 1-1v-3H5v3a1 1 0 0 0 1 1Z"
        stroke={color}
        strokeWidth={1.8}
        strokeLinejoin="round"
      />
    </Svg>
  );
}

/** Pull / download from peer. */
export function DownloadIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M12 4v10M8.5 10.5 12 14l3.5-3.5"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
      <Path
        d="M5 20h14"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
      />
    </Svg>
  );
}

/** Broadcast / LAN share waves for Files announce. */
export function BroadcastIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Circle cx={12} cy={12} r={2.2} fill={color} />
      <Path
        d="M8.2 8.2a5.4 5.4 0 0 0 0 7.6M15.8 8.2a5.4 5.4 0 0 1 0 7.6"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
      />
      <Path
        d="M5.4 5.4a9.4 9.4 0 0 0 0 13.2M18.6 5.4a9.4 9.4 0 0 1 0 13.2"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
        opacity={0.55}
      />
    </Svg>
  );
}

/** Header help (?) for feature tips. */
export function HelpCircleIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Circle cx={12} cy={12} r={9} stroke={color} strokeWidth={1.8} />
      <Path
        d="M9.6 9.2a2.5 2.5 0 0 1 4.7 1.1c0 1.5-2.3 2.2-2.3 2.2"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
      <Circle cx={12} cy={16.4} r={1} fill={color} />
    </Svg>
  );
}

export function CopyIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Rect x={8} y={8} width={12} height={12} rx={2} stroke={color} strokeWidth={1.8} />
      <Path
        d="M16 8V6a2 2 0 0 0-2-2H6a2 2 0 0 0-2 2v8a2 2 0 0 0 2 2h2"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
      />
    </Svg>
  );
}

export function RefreshIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M20 12a8 8 0 1 1-2.3-5.7L20 8"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
      <Path d="M20 4v4h-4" stroke={color} strokeWidth={1.8} strokeLinecap="round" strokeLinejoin="round" />
    </Svg>
  );
}

/** Key — room passphrase enable / secret entry. */
export function KeyIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Circle cx={8.5} cy={12.5} r={4.5} stroke={color} strokeWidth={1.8} />
      <Path
        d="M12.5 12.5h8M17 10.5v4M20 11.5v2"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </Svg>
  );
}

/** Shuffle — generate random passphrase / PIN. */
export function ShuffleIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M16 4h2.5a2.5 2.5 0 0 1 2.5 2.5V9M16 20h2.5a2.5 2.5 0 0 0 2.5-2.5V15M8 20H5.5A2.5 2.5 0 0 1 3 17.5V15M8 4H5.5A2.5 2.5 0 0 0 3 6.5V9"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
      <Path
        d="M8 12h8M10.5 9.5 8 12l2.5 2.5M13.5 14.5 16 12l-2.5-2.5"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </Svg>
  );
}

/** Checkmark — copy / success confirmation. */
export function CheckIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M6.5 12.5 10 16l7.5-8"
        stroke={color}
        strokeWidth={2}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </Svg>
  );
}

/** Two devices + arrow — Me → Device migration. */
export function DeviceMigrateIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Rect x={2.5} y={5} width={7} height={14} rx={1.4} stroke={color} strokeWidth={1.8} />
      <Rect x={14.5} y={5} width={7} height={14} rx={1.4} stroke={color} strokeWidth={1.8} />
      <Path
        d="M10.5 12h3M12.2 10.2L14 12l-1.8 1.8"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </Svg>
  );
}

/** Folder + transfer arrow — Me → Files Transfer (isolated ticket path). */
export function FilesTransferIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M3.5 8.5V7a1.5 1.5 0 0 1 1.5-1.5h5l1.8 2H19A1.5 1.5 0 0 1 20.5 9v8.5A1.5 1.5 0 0 1 19 19H5A1.5 1.5 0 0 1 3.5 17.5V8.5Z"
        stroke={color}
        strokeWidth={1.8}
        strokeLinejoin="round"
      />
      <Path
        d="M8 13.5h8M13.5 11l2.5 2.5L13.5 16"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </Svg>
  );
}

/** Double-quote — reply / quote in chat context menu. */
export function ReplyIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M7 7.5c0-2.5 2-4.5 4.5-4.5 2.2 0 4 1.3 4.8 3.2M17 7.5c0-2.5 2-4.5 4.5-4.5"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
      />
      <Path
        d="M5 12v5.5H10.5M19 12v5.5H13.5"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </Svg>
  );
}

/** Curved forward arrow — chat forward action. */
export function ForwardIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M4 12h12M12 6l6 6-6 6"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </Svg>
  );
}

/** Trash — delete message. */
export function DeleteIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path d="M5 7h14M9 7V5h6v2" stroke={color} strokeWidth={1.8} strokeLinecap="round" />
      <Path
        d="M7 7l.8 12h8.4L17 7"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </Svg>
  );
}

export function PowerOffIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path d="M12 3v8" stroke={color} strokeWidth={1.8} strokeLinecap="round" />
      <Path
        d="M7.2 6.8a8 8 0 1 0 9.6 0"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
      />
    </Svg>
  );
}
