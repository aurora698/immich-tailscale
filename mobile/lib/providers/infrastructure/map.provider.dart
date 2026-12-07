import 'package:hooks_riverpod/hooks_riverpod.dart';
import 'package:immich_mobile/domain/models/map.model.dart' as map_model;
import 'package:immich_mobile/domain/services/map.service.dart';
import 'package:immich_mobile/presentation/widgets/map/map.state.dart';
import 'package:immich_mobile/providers/infrastructure/db.provider.dart';
import 'package:immich_mobile/providers/infrastructure/timeline.provider.dart';
import 'package:immich_mobile/providers/user.provider.dart';
import 'package:maplibre_gl/maplibre_gl.dart';

const defaultXianLocation = LatLng(34.3416, 108.9398);

LatLng? findDensestPhotoLocation(List<map_model.Marker> markers) {
  if (markers.isEmpty) {
    return null;
  }

  final buckets = <String, List<LatLng>>{};
  for (final marker in markers) {
    final lat = marker.location.latitude;
    final lng = marker.location.longitude;
    if (lat == 0 && lng == 0) {
      continue;
    }
    final key = '${lat.round()},${lng.round()}';
    (buckets[key] ??= []).add(marker.location);
  }
  if (buckets.isEmpty) {
    return null;
  }

  List<LatLng> bestBucket = const [];
  for (final bucket in buckets.values) {
    if (bucket.length > bestBucket.length) {
      bestBucket = bucket;
    }
  }

  double sumLat = 0;
  double sumLng = 0;
  for (final point in bestBucket) {
    sumLat += point.latitude;
    sumLng += point.longitude;
  }
  return LatLng(sumLat / bestBucket.length, sumLng / bestBucket.length);
}

final defaultMapCenterProvider = FutureProvider.autoDispose<LatLng>(
  (ref) async {
    try {
      final markers = await ref.watch(mapServiceProvider).getMarkers(null);
      return findDensestPhotoLocation(markers) ?? defaultXianLocation;
    } catch (_) {
      return defaultXianLocation;
    }
  },
  dependencies: [mapServiceProvider],
);

final mapServiceProvider = Provider<MapService>(
  (ref) {
    final user = ref.watch(currentUserProvider);
    if (user == null) {
      throw Exception('User must be logged in to access map');
    }

    final users = ref.watch(mapStateProvider).withPartners
        ? ref.watch(timelineUsersProvider).valueOrNull ?? [user.id]
        : [user.id];

    final mapFactory = MapFactory(mapRepository: ref.watch(driftProvider).mapRepository);
    final mapService = mapFactory.remote(users, ref.watch(mapStateProvider).toOptions());
    return mapService;
  },
  // Empty dependencies to inform the framework that this provider
  // might be used in a ProviderScope
  dependencies: const [],
);
