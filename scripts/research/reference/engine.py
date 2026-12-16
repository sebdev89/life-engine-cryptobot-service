#!/usr/bin/env python3
"""Replay Laboratory 2 panel rules and blends using only the Python standard library."""

import csv
import gzip
import json
import math
import sys
from array import array
from datetime import date, timedelta
from statistics import median


EPOCH = date(1970, 1, 1)
DAY_SECONDS = 86400
GRACE_DAYS = 7
STRENGTH_KINDS = ('relative_strength', 'risk_adjusted_strength')


def deviation(values):
    """Population standard deviation, computed in two passes."""
    mean = sum(values) / len(values)
    return math.sqrt(sum((x - mean) ** 2 for x in values) / len(values))


class Asset:
    def __init__(self, rows):
        rows.sort()
        self.first = rows[0][0]
        self.last_candle = rows[-1][0]
        self.last = self.last_candle + GRACE_DAYS
        self.closes = array('d')
        self.opens = array('d')
        self.volumes = array('d')
        self.returns = array('d')
        self.vol_cache = {}

        previous = None
        for day, opening, closing, volume in rows:
            index = day - self.first
            if index < len(self.closes):
                raise ValueError('Duplicate candle for an asset and UTC day')
            while len(self.closes) < index:
                self.closes.append(previous)
                self.opens.append(0.0)
                self.volumes.append(0.0)
                self.returns.append(0.0)
            self.closes.append(closing)
            self.opens.append(opening)
            self.volumes.append(volume)
            self.returns.append(0.0 if previous is None else closing / previous - 1.0)
            previous = closing

        # Silence after the final candle may still be a suspension.
        for _ in range(GRACE_DAYS):
            self.closes.append(previous)
            self.opens.append(0.0)
            self.volumes.append(0.0)
            self.returns.append(0.0)

    def alive(self, day):
        return self.first <= day <= self.last

    def close(self, day):
        return self.closes[day - self.first]

    def opening(self, day):
        return self.opens[day - self.first]

    def volume(self, day):
        return self.volumes[day - self.first]

    def volume_median(self, day):
        # The slice ends immediately before the monthly selection day.
        i = day - self.first
        if i < 200 or i > len(self.volumes):
            return None
        if min(self.volumes[i - 200:i]) <= 0.0:
            return None
        value = median(self.volumes[i - 30:i])
        return value if value >= 1_000_000.0 else None

    def daily_volume(self, day):
        i = day - self.first + 1
        return sum(self.volumes[max(0, i - 30):i]) / 30.0

    def mean(self, day, length):
        end = day - self.first + 1
        return sum(self.closes[end - length:end]) / length

    def previous_high(self, day, length):
        end = day - self.first
        return max(self.closes[end - length:end])

    def previous_low(self, day, length):
        end = day - self.first
        return min(self.closes[end - length:end])

    def change(self, day, length):
        return self.close(day) / self.close(day - length) - 1.0

    def rsi(self, day, length):
        end = day - self.first + 1
        gains = losses = 0.0
        for r in self.returns[end - length:end]:
            if r > 0.0:
                gains += r
            elif r < 0.0:
                losses -= r
        total = gains + losses
        return 100.0 * gains / total if total else 50.0

    def volatility(self, day, length):
        # Rules and overlapping squeeze windows can share cached deviations.
        cache = self.vol_cache.setdefault(length, {})
        if day not in cache:
            end = day - self.first + 1
            cache[day] = deviation(self.returns[end - length:end])
        return cache[day]

    def squeeze(self, day, length, threshold):
        begin = max(day - 200, self.first + length)
        count = day - begin
        if count < 60:
            return False
        current = self.volatility(day, length)
        below = sum(self.volatility(i, length) < current for i in range(begin, day))
        return 100.0 * below / count <= threshold


def read_panel(path):
    grouped = {}
    with gzip.open(path, 'rt', encoding='utf-8-sig', newline='') as source:
        for row in csv.reader(source):
            if not row:
                continue
            if row[0] == 'asset' and row[1] == 'epochSecond':
                continue
            name, epoch, opening, high, low, closing, volume = row
            day = int(epoch) // DAY_SECONDS
            opening = float(opening)
            closing = float(closing)
            volume = float(volume)
            if not (math.isfinite(opening) and opening > 0.0 and
                    math.isfinite(closing) and closing > 0.0 and
                    math.isfinite(volume) and volume >= 0.0):
                raise ValueError('Invalid price or volume for ' + name)
            grouped.setdefault(name, []).append((day, opening, closing, volume))

    if not grouped:
        return {}, None, None

    assets = {}
    for name in sorted(grouped):
        assets[name] = Asset(grouped.pop(name))
    first = min(a.first for a in assets.values())
    # The panel calendar ends at the final actual candle in the file.
    last = max(a.last_candle for a in assets.values())
    return assets, first, last


def build_calendar(assets, first, last):
    """Return the daily universes and first executable decision day."""
    universes = {}
    start = None
    if first is None:
        return universes, start
    universe = ()
    for day in range(first, last + 1):
        calendar_day = EPOCH + timedelta(days=day)
        if calendar_day.day == 1 or day == first:
            ranked = []
            for name, asset in assets.items():
                value = asset.volume_median(day)
                if value is not None:
                    ranked.append((-value, name))
            ranked.sort()
            universe = tuple(name for _, name in ranked[:20])
        universes[day] = universe
        if start is None and len(universe) >= 10:
            start = day
    return universes, start


def ratio_signal(assets, candidates, day, length, enter, exit_level, previous):
    if len(candidates) < 2:
        return set()
    a_name, b_name = candidates[:2]
    a, b = assets[a_name], assets[b_name]
    if (not a.alive(day) or not b.alive(day) or
            a.first > day - length or b.first > day - length):
        return set()
    ratios = [math.log(a.close(i) / b.close(i))
              for i in range(day - length + 1, day + 1)]
    mean = sum(ratios) / length
    sd = deviation(ratios)
    z = (ratios[-1] - mean) / sd if sd else 0.0
    active = set()
    if z < -enter or (a_name in previous and z < -exit_level):
        active.add(a_name)
    if z > enter or (b_name in previous and z > exit_level):
        active.add(b_name)
    return active


def individual_signal(asset, day, signal, was_on):
    kind = signal['kind']
    length = signal['lookbackDays']
    second = signal['secondDays']
    enter = signal['enter']
    exit_level = signal['exit']
    close = asset.close(day)

    if kind == 'return_sign':
        return (100.0 * asset.change(day, length) > enter and
                (second <= 0 or (asset.first <= day - second and
                                 100.0 * asset.change(day, second) > enter)))

    if kind == 'above_average':
        return close > asset.mean(day, length)

    if kind == 'average_cross':
        return (asset.first <= day - second and
                asset.mean(day, length) > asset.mean(day, second))

    if kind == 'channel_breakout':
        if was_on:
            return (asset.first <= day - second and
                    close >= asset.previous_low(day, second))
        return close > asset.previous_high(day, length)

    if kind == 'rsi':
        value = asset.rsi(day, length)
        return value <= exit_level if was_on else value < enter

    if kind == 'pullback_in_trend':
        value = asset.rsi(day, length)
        if was_on:
            return value <= exit_level
        return (asset.first <= day - second and
                close > asset.mean(day, second) and value < enter)

    if kind == 'volatility_squeeze':
        if asset.first > day - second:
            return False
        if was_on:
            return close >= asset.previous_low(day, second)
        return (close > asset.previous_high(day, second) and
                asset.squeeze(day, length, enter))

    raise ValueError('Unknown signal kind: ' + str(kind))


def decide(assets, universe, day, rule, previous):
    signal = rule['signal']
    kind = signal['kind']
    length = signal['lookbackDays']
    if kind == 'ratio_zscore':
        candidates = universe[:2]
        active = ratio_signal(assets, candidates, day, length, signal['enter'],
                              signal['exit'], previous)
        slots = 1
    else:
        candidates = universe[:rule['universeTop']]
        eligible = [name for name in candidates
                    if assets[name].alive(day) and assets[name].first <= day - length]
        if kind in STRENGTH_KINDS:
            slots = signal['hold']
            ranked = []
            for name in eligible:
                asset = assets[name]
                change = asset.change(day, length)
                if change > 0.0:
                    score = change
                    if kind == 'risk_adjusted_strength':
                        score /= max(0.0001, asset.volatility(day, length))
                    ranked.append((-score, name))
            ranked.sort()
            active = {name for _, name in ranked[:slots]}
        else:
            slots = len(candidates)
            active = {name for name in eligible
                      if individual_signal(assets[name], day, signal, name in previous)}

    if not active:
        return active, {}

    if rule['sizing'] == 'equal':
        weights = {name: 1.0 / slots for name in candidates if name in active}
    elif rule['sizing'] == 'inverse_volatility':
        inverse = {}
        for name in candidates:
            asset = assets[name]
            # An ended asset can remain in the fixed monthly universe.
            # Extend its last close solely for the volatility denominator.
            if day <= asset.last:
                vol = asset.volatility(day, 30)
            else:
                end = len(asset.returns)
                missing = min(30, day - asset.last)
                values = list(asset.returns[end - (30 - missing):end])
                values.extend([0.0] * missing)
                vol = deviation(values)
            inverse[name] = 1.0 / max(0.0001, vol)
        total = sum(inverse.values())
        factor = len(candidates) / slots
        weights = {name: min(1.0, factor * inverse[name] / total)
                   for name in candidates if name in active}
    else:
        raise ValueError('Unknown sizing: ' + str(rule['sizing']))

    total = sum(weights.values())
    if total > 1.0:
        weights = {name: weight / total for name, weight in weights.items()}
    return active, weights


def decide_blend(assets, universe, day, parts, previous):
    """Decide each part independently and average its final target weights."""
    active = []
    totals = {}
    for part, memory in zip(parts, previous):
        current, weights = decide(assets, universe, day, part, memory)
        active.append(current)
        for name, weight in weights.items():
            totals[name] = totals.get(name, 0.0) + weight

    # A missing asset contributes zero, including when a part is entirely cash.
    weights = {name: total / len(parts) for name, total in totals.items()}
    return active, weights


def preserved_share(assets, universe, day, preserve, wanted):
    """Share of the wanted weights that the limits on risk allow."""
    length = preserve['filterDays']
    if length > 0:
        leader = assets[universe[0]] if universe else None
        if (leader is None or not leader.alive(day) or leader.first > day - length or
                leader.close(day) <= leader.mean(day, length)):
            return 0.0
    series = []
    for i in range(day - 29, day + 1):
        total = 0.0
        for name, weight in wanted.items():
            asset = assets[name]
            if asset.first < i <= asset.last:
                total += weight * asset.returns[i - asset.first]
        series.append(total)
    yearly = 100.0 * math.sqrt(365.0) * deviation(series)
    return min(1.0, preserve['volatility'] / yearly) if yearly else 1.0


def trade(assets, day, cash, units, weights, equity_open):
    execution_day = day + 1
    sells = []
    buys = []
    for name in sorted(set(units) | set(weights)):
        asset = assets[name]
        if not asset.alive(execution_day):
            continue
        opening = asset.opening(execution_day)
        if not opening or asset.volume(execution_day) <= 0.0:
            continue
        weight = weights.get(name, 0.0)
        value = units.get(name, 0.0) * opening
        wanted = weight * equity_open - value
        if weight != 0.0 and abs(wanted) < max(10.0, 0.2 * weight * equity_open):
            continue
        if wanted == 0.0:
            continue
        daily = asset.daily_volume(day)
        if daily <= 0.0:
            continue
        order = (name, opening, weight, value, abs(wanted), daily)
        if wanted < 0.0:
            sells.append(order)
        else:
            buys.append(order)

    for selling, orders in ((True, sells), (False, buys)):
        for name, opening, weight, value, wanted, daily in orders:
            size = min(wanted, value if selling else cash, 0.01 * daily)
            if size <= 0.0 or (size < 10.0 and weight != 0.0):
                continue
            rate = 0.003 + 0.002 + 0.05 * math.sqrt(size / daily)
            if selling:
                cash += size * (1.0 - rate)
                if size == value:
                    del units[name]
                else:
                    remaining = units[name] - size / opening
                    if remaining > 0.0:
                        units[name] = remaining
                    else:
                        del units[name]
            else:
                cash -= size
                units[name] = units.get(name, 0.0) + size * (1.0 - rate) / opening
    return cash


def execute(assets, universes, start, end, rule, output):
    if start is None:
        return
    cash = 1000.0
    previous_equity = 1000.0
    units = {}
    parts = rule.get('parts')
    if parts is not None:
        # Blends decide daily, with separate signal memory for each part.
        active = [set() for _ in parts]
        interval = 1
    else:
        active = set()
        interval = rule['rebalanceDays']

    preserve = rule.get('preserve')
    for day in range(start, end):
        decision = (day - start) % interval == 0
        if decision:
            if parts is not None:
                active, weights = decide_blend(assets, universes[day], day, parts, active)
            else:
                active, weights = decide(assets, universes[day], day, rule, active)

        if preserve is not None:
            if decision:
                wanted = weights
            share = preserved_share(assets, universes[day], day, preserve, wanted)
            weights = {name: share * weight for name, weight in wanted.items() if share > 0.0}
            decision = True

        following = day + 1
        for name in sorted(units):
            asset = assets[name]
            # Liquidate only after all seven grace days have elapsed.
            if asset.last < following:
                cash += units.pop(name) * asset.closes[-1] * (1.0 - 0.10 - 0.005)

        equity_open = cash
        for name in sorted(units):
            asset = assets[name]
            price = asset.opening(following) or asset.close(following)
            equity_open += units[name] * price

        if decision:
            cash = trade(assets, day, cash, units, weights, equity_open)

        equity = cash
        for name in sorted(units):
            equity += units[name] * assets[name].close(following)
        daily_return = equity / previous_equity - 1.0
        stamp = (EPOCH + timedelta(days=following)).isoformat()
        output.write(stamp + ',' + repr(daily_return) + '\n')
        previous_equity = equity


def validate_rule(rule):
    if not isinstance(rule, dict):
        raise ValueError('A rule or blend must be a JSON object')
    if 'parts' in rule:
        parts = rule['parts']
        if not isinstance(parts, list) or not parts:
            raise ValueError('A blend requires a nonempty list of rules')
        for part in parts:
            if not isinstance(part, dict) or 'parts' in part:
                raise ValueError('Each blend part must be an individual rule')
            validate_rule(part)
        return

    signal = rule['signal']
    kind = signal['kind']
    kinds = {'return_sign', 'above_average', 'average_cross', 'channel_breakout',
             'relative_strength', 'risk_adjusted_strength', 'rsi',
             'pullback_in_trend', 'ratio_zscore', 'volatility_squeeze'}
    if kind not in kinds:
        raise ValueError('Unknown signal kind: ' + str(kind))
    if rule['sizing'] not in ('equal', 'inverse_volatility'):
        raise ValueError('Unknown sizing: ' + str(rule['sizing']))
    if rule['rebalanceDays'] <= 0 or signal['lookbackDays'] <= 0:
        raise ValueError('rebalanceDays and lookbackDays must be positive')
    if rule['universeTop'] < 0:
        raise ValueError('universeTop must be nonnegative')
    if kind in STRENGTH_KINDS and signal['hold'] <= 0:
        raise ValueError(kind + ' requires a positive hold')
    if kind in ('average_cross', 'channel_breakout', 'pullback_in_trend',
                'volatility_squeeze') and signal['secondDays'] <= 0:
        raise ValueError(kind + ' requires a positive secondDays')


def main(argv):
    if len(argv) < 4 or len(argv) % 2 != 0:
        raise SystemExit('Usage: engine.py PANEL.csv.gz RULE.json OUT.csv [RULE.json OUT.csv ...]')
    assets, first, last = read_panel(argv[1])
    universes, start = build_calendar(assets, first, last)
    for index in range(2, len(argv), 2):
        with open(argv[index], encoding='utf-8') as source:
            rule = json.load(source)
        validate_rule(rule)
        with open(argv[index + 1], 'w', encoding='utf-8', newline='') as output:
            execute(assets, universes, start, last, rule, output)


if __name__ == '__main__':
    main(sys.argv)
