import Svg, { Circle, Path } from 'react-native-svg';

type IconProps = {
  size?: number;
  color: string;
};

export function GearIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M12 15.5a3.5 3.5 0 1 0 0-7 3.5 3.5 0 0 0 0 7Z"
        stroke={color}
        strokeWidth={1.8}
      />
      <Path
        d="M19.4 13.5a7.8 7.8 0 0 0 .1-3l2-1.2-2-3.5-2.3.7a7.6 7.6 0 0 0-2.6-1.5L14.5 2h-5L9.4 5.5a7.6 7.6 0 0 0-2.6 1.5L4.5 6.3l-2 3.5 2 1.2a7.8 7.8 0 0 0 0 3l-2 1.2 2 3.5 2.3-.7a7.6 7.6 0 0 0 2.6 1.5L9.5 22h5l.6-3.5a7.6 7.6 0 0 0 2.6-1.5l2.3.7 2-3.5-2-1.2Z"
        stroke={color}
        strokeWidth={1.8}
        strokeLinejoin="round"
      />
    </Svg>
  );
}

export function EyeIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M2.5 12C4.8 7.6 8.2 5 12 5s7.2 2.6 9.5 7c-2.3 4.4-5.7 7-9.5 7s-7.2-2.6-9.5-7Z"
        stroke={color}
        strokeWidth={1.8}
        strokeLinejoin="round"
      />
      <Circle cx={12} cy={12} r={3} stroke={color} strokeWidth={1.8} />
    </Svg>
  );
}

export function EyeOffIcon({ size = 22, color }: IconProps) {
  return (
    <Svg width={size} height={size} viewBox="0 0 24 24" fill="none">
      <Path
        d="M3 3l18 18M10.6 10.6A3 3 0 0 0 12 15a3 3 0 0 0 2.4-1.2M6.7 6.7C4.6 8.2 3 10.4 2.5 12c2.3 4.4 5.7 7 9.5 7 1.8 0 3.5-.5 5-1.4M9.9 5.2A10.7 10.7 0 0 1 12 5c3.8 0 7.2 2.6 9.5 7a11.2 11.2 0 0 1-4.1 4.6"
        stroke={color}
        strokeWidth={1.8}
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </Svg>
  );
}
