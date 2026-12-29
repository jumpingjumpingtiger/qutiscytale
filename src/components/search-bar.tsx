import { useState } from 'react';
import { StyleSheet, TextInput, View } from 'react-native';
import { InteractionPressable as Pressable } from '@/components/interaction-pressable';

import { CloseIcon, SearchIcon } from '@/components/qr-icons';
import { Spacing } from '@/constants/theme';
import { useTheme } from '@/hooks/use-theme';

export function SearchBar({
  value,
  onChangeText,
  placeholder,
  onActiveChange,
}: {
  value: string;
  onChangeText: (text: string) => void;
  placeholder: string;
  onActiveChange?: (active: boolean) => void;
}) {
  const theme = useTheme();
  const hasQuery = value.trim().length > 0;

  function clearAndExit() {
    onChangeText('');
    onActiveChange?.(false);
  }

  return (
    <View
      style={[
        styles.wrap,
        { backgroundColor: theme.background },
      ]}>
      <View
        style={[
          styles.field,
          {
            backgroundColor: theme.backgroundElement,
          },
        ]}>
        <View style={styles.leading} pointerEvents="none">
          <SearchIcon size={16} color={theme.textSecondary} />
        </View>
        <TextInput
          value={value}
          onChangeText={(text) => {
            onChangeText(text);
            // Only enter search mode once there is a query — empty focus must not blank the tab.
            onActiveChange?.(text.trim().length > 0);
          }}
          placeholder={placeholder}
          placeholderTextColor={theme.textSecondary}
          style={[styles.input, { color: theme.text }]}
          autoCorrect={false}
          autoCapitalize="none"
          autoComplete="off"
          returnKeyType="search"
          onSubmitEditing={() => {
            if (!value.trim()) onActiveChange?.(false);
          }}
        />
        {hasQuery ? (
          <Pressable
            accessibilityRole="button"
            accessibilityLabel="Clear search"
            hitSlop={8}
            onPress={clearAndExit}
            style={styles.trailing}>
            <CloseIcon size={16} color={theme.textSecondary} />
          </Pressable>
        ) : (
          <View style={styles.trailing} />
        )}
      </View>
    </View>
  );
}

const styles = StyleSheet.create({
  wrap: {
    paddingHorizontal: Spacing.three,
    paddingVertical: Spacing.two,
  },
  field: {
    flexDirection: 'row',
    alignItems: 'center',
    borderRadius: 12,
    paddingRight: 4,
    minHeight: 40,
  },
  leading: {
    width: 36,
    height: 36,
    alignItems: 'center',
    justifyContent: 'center',
  },
  trailing: {
    width: 36,
    height: 36,
    alignItems: 'center',
    justifyContent: 'center',
  },
  input: {
    flex: 1,
    fontSize: 16,
    paddingVertical: 8,
  },
});
