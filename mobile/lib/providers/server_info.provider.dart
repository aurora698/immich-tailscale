import 'dart:async';
import 'dart:convert';

import 'package:hooks_riverpod/hooks_riverpod.dart';
import 'package:immich_mobile/domain/models/store.model.dart';
import 'package:immich_mobile/domain/models/user.model.dart';
import 'package:immich_mobile/entities/store.entity.dart';
import 'package:immich_mobile/models/server_info/server_config.model.dart';
import 'package:immich_mobile/models/server_info/server_disk_info.model.dart';
import 'package:immich_mobile/models/server_info/server_features.model.dart';
import 'package:immich_mobile/models/server_info/server_info.model.dart';
import 'package:immich_mobile/models/server_info/server_version.model.dart';
import 'package:immich_mobile/services/server_info.service.dart';
import 'package:immich_mobile/utils/semver.dart';
import 'package:logging/logging.dart';
import 'package:package_info_plus/package_info_plus.dart';

const _defaultServerConfig = ServerConfig(
  trashDays: 30,
  oauthButtonText: '',
  externalDomain: '',
  mapLightStyleUrl: 'https://tiles.immich.cloud/v1/style/light.json',
  mapDarkStyleUrl: 'https://tiles.immich.cloud/v1/style/dark.json',
);

const _defaultServerFeatures = ServerFeatures(
  map: true,
  trash: true,
  oauthEnabled: false,
  passwordLogin: true,
);

class ServerInfoNotifier extends StateNotifier<ServerInfo> {
  ServerInfoNotifier(this._serverInfoService)
    : super(
        ServerInfo(
          serverVersion: const ServerVersion(major: 0, minor: 0, patch: 0),
          // Seeded from the values cached for this server URL, so the first
          // frame already uses the right map styles instead of the defaults.
          serverFeatures: ServerInfoCache.readFeatures() ?? _defaultServerFeatures,
          serverConfig: ServerInfoCache.readConfig() ?? _defaultServerConfig,
          serverDiskInfo: const ServerDiskInfo(
            diskAvailable: "0",
            diskSize: "0",
            diskUse: "0",
            diskUsagePercentage: 0,
          ),
          versionStatus: VersionStatus.upToDate,
        ),
      );

  final ServerInfoService _serverInfoService;
  final _log = Logger("ServerInfoNotifier");

  Future<ServerInfo> getServerInfo() async {
    // The cache may have been written by another engine (or be stale after a
    // server switch), so re-apply it before the requests below patch the state.
    _restoreCachedServerInfo();

    // Independent endpoints: waiting for them one after another made the map
    // pick up its style only after three round-trips.
    await Future.wait<void>([getServerVersion(), getServerFeatures(), getServerConfig()]);
    await _serverInfoService.refreshSupportedFileExtensions();
    return state;
  }

  Future<void> getServerVersion() async {
    try {
      final serverVersion = await _serverInfoService.getServerVersion();

      // using isClientOutOfDate since that will show to users regardless of if they are an admin
      if (serverVersion == null) {
        state = state.copyWith(versionStatus: VersionStatus.error);
        return;
      }

      await _checkServerVersionMismatch(serverVersion);
    } catch (e, stackTrace) {
      _log.severe("Failed to get server version", e, stackTrace);
      state = state.copyWith(versionStatus: VersionStatus.error);
      return;
    }
  }

  Future<void> _checkServerVersionMismatch(ServerVersion serverVersion, {ServerVersion? latestVersion}) async {
    state = state.copyWith(serverVersion: serverVersion, latestVersion: latestVersion ?? state.latestVersion);

    final packageInfo = await PackageInfo.fromPlatform();
    final SemVer clientVersion = SemVer.fromString(packageInfo.version);

    if (serverVersion < clientVersion || (latestVersion != null && serverVersion < latestVersion)) {
      state = state.copyWith(versionStatus: VersionStatus.serverOutOfDate);
      return;
    }

    if (clientVersion < serverVersion && clientVersion.differenceType(serverVersion) != SemVerType.patch) {
      state = state.copyWith(versionStatus: VersionStatus.clientOutOfDate);
      return;
    }

    state = state.copyWith(versionStatus: VersionStatus.upToDate);
  }

  void handleReleaseInfo(ServerVersion serverVersion, ServerVersion? latestVersion) {
    // Update local server version
    unawaited(_checkServerVersionMismatch(serverVersion, latestVersion: latestVersion));
  }

  Future<void> getServerFeatures() async {
    final serverFeatures = await _serverInfoService.getServerFeatures();
    if (serverFeatures == null) {
      // Keep whatever was cached for this server rather than reverting to the
      // defaults on a failed refresh.
      return;
    }
    state = state.copyWith(serverFeatures: serverFeatures);
    ServerInfoCache.writeFeatures(serverFeatures);
  }

  Future<void> getServerConfig() async {
    final serverConfig = await _serverInfoService.getServerConfig();
    if (serverConfig == null) {
      return;
    }
    state = state.copyWith(serverConfig: serverConfig);
    ServerInfoCache.writeConfig(serverConfig);
  }

  void _restoreCachedServerInfo() {
    final config = ServerInfoCache.readConfig();
    final features = ServerInfoCache.readFeatures();
    if (config == null && features == null) {
      return;
    }
    state = state.copyWith(
      serverConfig: config ?? state.serverConfig,
      serverFeatures: features ?? state.serverFeatures,
    );
  }
}

/// Persists [ServerConfig] and [ServerFeatures] per server URL.
///
/// Both payloads are stored as a `{serverUrl: value}` JSON object under
/// [StoreKey.serverConfigCache] / [StoreKey.serverFeaturesCache]; the oldest
/// entries are dropped once more than [_maxServers] servers have been seen.
class ServerInfoCache {
  static const _maxServers = 3;

  static ServerConfig? readConfig() => _read(StoreKey.serverConfigCache, _configFromJson);

  static ServerFeatures? readFeatures() => _read(StoreKey.serverFeaturesCache, _featuresFromJson);

  static void writeConfig(ServerConfig config) => _write(StoreKey.serverConfigCache, _configToJson(config));

  static void writeFeatures(ServerFeatures features) {
    _write(StoreKey.serverFeaturesCache, _featuresToJson(features));
  }

  static T? _read<T>(StoreKey<String> key, T Function(Map<String, dynamic> json) fromJson) {
    final serverUrl = _currentServerUrl();
    final entry = serverUrl == null ? null : _decode(key)[serverUrl];
    if (entry is! Map) {
      return null;
    }
    try {
      return fromJson(entry.cast<String, dynamic>());
    } catch (_) {
      // A payload written by an older version: ignore it and let the network
      // refresh overwrite the entry.
      return null;
    }
  }

  static void _write(StoreKey<String> key, Map<String, dynamic> value) {
    final serverUrl = _currentServerUrl();
    if (serverUrl == null) {
      return;
    }
    final entries = _decode(key)
      ..remove(serverUrl)
      ..[serverUrl] = value;
    while (entries.length > _maxServers) {
      entries.remove(entries.keys.first);
    }
    // Fire and forget: a failed cache write must never break the caller, the
    // in-memory state is already correct.
    Store.put(key, jsonEncode(entries)).ignore();
  }

  static Map<String, dynamic> _decode(StoreKey<String> key) {
    try {
      final raw = Store.tryGet(key);
      if (raw == null) {
        return {};
      }
      final decoded = jsonDecode(raw);
      return decoded is Map<String, dynamic> ? Map.of(decoded) : {};
    } catch (_) {
      return {};
    }
  }

  static String? _currentServerUrl() {
    try {
      final url = Store.tryGet(StoreKey.serverUrl);
      return url != null && url.isNotEmpty ? url : null;
    } catch (_) {
      // The store is not ready yet (early bootstrap, unit tests).
      return null;
    }
  }

  static Map<String, dynamic> _configToJson(ServerConfig config) => {
    'trashDays': config.trashDays,
    'oauthButtonText': config.oauthButtonText,
    'externalDomain': config.externalDomain,
    'mapLightStyleUrl': config.mapLightStyleUrl,
    'mapDarkStyleUrl': config.mapDarkStyleUrl,
  };

  static ServerConfig _configFromJson(Map<String, dynamic> json) => ServerConfig(
    trashDays: json['trashDays'] as int? ?? _defaultServerConfig.trashDays,
    oauthButtonText: json['oauthButtonText'] as String? ?? _defaultServerConfig.oauthButtonText,
    externalDomain: json['externalDomain'] as String? ?? _defaultServerConfig.externalDomain,
    mapLightStyleUrl: json['mapLightStyleUrl'] as String? ?? _defaultServerConfig.mapLightStyleUrl,
    mapDarkStyleUrl: json['mapDarkStyleUrl'] as String? ?? _defaultServerConfig.mapDarkStyleUrl,
  );

  static Map<String, dynamic> _featuresToJson(ServerFeatures features) => {
    'trash': features.trash,
    'map': features.map,
    'oauthEnabled': features.oauthEnabled,
    'passwordLogin': features.passwordLogin,
    'ocr': features.ocr,
    'smartSearch': features.smartSearch,
  };

  static ServerFeatures _featuresFromJson(Map<String, dynamic> json) => ServerFeatures(
    trash: json['trash'] as bool? ?? _defaultServerFeatures.trash,
    map: json['map'] as bool? ?? _defaultServerFeatures.map,
    oauthEnabled: json['oauthEnabled'] as bool? ?? _defaultServerFeatures.oauthEnabled,
    passwordLogin: json['passwordLogin'] as bool? ?? _defaultServerFeatures.passwordLogin,
    ocr: json['ocr'] as bool? ?? _defaultServerFeatures.ocr,
    smartSearch: json['smartSearch'] as bool? ?? _defaultServerFeatures.smartSearch,
  );
}

final serverInfoProvider = StateNotifierProvider<ServerInfoNotifier, ServerInfo>((ref) {
  return ServerInfoNotifier(ref.read(serverInfoServiceProvider));
});

final versionWarningPresentProvider = Provider.family<bool, UserDto?>((ref, user) {
  final serverInfo = ref.watch(serverInfoProvider);
  return switch (serverInfo.versionStatus) {
    VersionStatus.clientOutOfDate || VersionStatus.error => true,
    VersionStatus.serverOutOfDate => serverInfo.latestVersion != null && (user?.isAdmin ?? false),
    VersionStatus.upToDate => false,
  };
});
