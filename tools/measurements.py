"""Read measurements across the engine rename without rewriting Git notes or caches."""
import json


def _metric_name(key):
    if key == 'Scriptajav' or key.startswith('Scriptajav_'):
        return 'Rocksteady' + key.removeprefix('Scriptajav')
    if key == 'scriptajav' or key.startswith('scriptajav-'):
        return 'rocksteady' + key.removeprefix('scriptajav')
    return key


def read_measurements(text):
    # Only metric and artifact keys change. Preserve commit subjects and evidence verbatim.
    return json.loads(text, object_hook=lambda row: {_metric_name(k): v for k, v in row.items()})
