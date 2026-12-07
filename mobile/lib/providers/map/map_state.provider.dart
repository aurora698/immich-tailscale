import 'dart:async';

import 'package:flutter/material.dart';
import 'package:hooks_riverpod/hooks_riverpod.dart';
import 'package:immich_mobile/models/map/map_state.model.dart';
import 'package:immich_mobile/providers/infrastructure/settings.provider.dart';
import 'package:immich_mobile/providers/server_info.provider.dart';

final mapStateNotifierProvider = NotifierProvider<MapStateNotifier, MapState>(MapStateNotifier.new);

class MapStateNotifier extends Notifier<MapState> {
  @override
  MapState build() {
    // Both inputs arrive late: a filter/theme change is persisted before it is
    // observed back from the settings store, and the ServerConfig (or its
    // cached copy) only shows up after the first round-trip. Watch them so a
    // late value still reaches the map instead of being frozen at first build.
    final mapConfig = ref.watch(appConfigProvider.select((config) => config.map));
    final (lightStyleUrl, darkStyleUrl) = ref.watch(
      serverInfoProvider.select(
        (info) => (info.serverConfig.mapLightStyleUrl, info.serverConfig.mapDarkStyleUrl),
      ),
    );

    return MapState(
      themeMode: mapConfig.themeMode,
      showFavoriteOnly: mapConfig.favoritesOnly,
      includeArchived: mapConfig.includeArchived,
      withPartners: mapConfig.withPartners,
      relativeTime: mapConfig.relativeDays,
      lightStyleFetched: AsyncData(lightStyleUrl),
      darkStyleFetched: AsyncData(darkStyleUrl),
    );
  }

  void switchTheme(ThemeMode mode) {
    unawaited(ref.read(settingsProvider).write(.mapThemeMode, mode));
    state = state.copyWith(themeMode: mode);
  }
}
