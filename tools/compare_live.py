#!/usr/bin/env python3
"""
Compare the items that the old hnapp (Python, hnapp.com) and the new one (Scala, new.hnapp.com) return for the
same queries, using their /json output. Run it while both are live, before switching hnapp.com over.

The two apps don't hold the same items, so each query is compared only within the id window that both cover:
- below the newest id that both returned (items newer than that are ingestion lag on one side),
- above the oldest id on a full page (has_more_items), on either side, since the other side's page may end later,
- and not older than the new app's retention (its oldest story, from /status).
HN ids grow over time, so an id window is a time window.

Queries are read from `top_queries.py --tabs` output (~/code/misc/hnapp/tools), in file order (most subscribers
first). Each query's old and new responses are fetched at about the same time, one query at a time, to go easy
on the old server.

Output: totals, then one row per query that differs, then the differing items of each such query, so that the
reason (stemming, scores, ...) can be told from the items. Items found by both are compared by score as well:
the old app stops refreshing scores, so `score>N` results differ when its scores are stale.
Differing items are looked up on the official HN API, for their current score and whether they're dead or deleted.

Usage:
	python3 compare_live.py [--limit N] [--pages N] [--save DIR | --load DIR] [--details N] TOP_QUERIES_TSV

--save writes the responses to DIR, --load reads them from DIR instead of fetching, to re-run the analysis.
"""

import argparse
import concurrent.futures
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request


OLD_URL = 'http://hnapp.com'
NEW_URL = 'https://new.hnapp.com'
HN_ITEM_URL = 'https://hacker-news.firebaseio.com/v0/item/%d.json'
TIMEOUT_SECONDS = 60
DELAY_SECONDS = 0.2  # Between queries, for the old server
MAX_ALIGN_WIDTH = 50
SNIPPET_LENGTH = 90


def read_queries(path, limit):
	"""[(subs, reqs, query)] from top_queries.py --tabs output"""
	queries = []
	with open(path, encoding='utf-8') as f:
		for line in f:
			cols = line.rstrip('\n').split('\t')
			if len(cols) >= 6 and cols[0].strip().isdigit():
				query = cols[5]
				queries.append((int(cols[1]), int(cols[0]), '' if query == '""' else query))
	return queries[:limit] if limit else queries


def fetch(base, path):
	"""(status, parsed json or None, seconds)"""
	start = time.time()
	request = urllib.request.Request(base + path, headers={'User-Agent': 'hnapp compare_live.py'})
	try:
		with urllib.request.urlopen(request, timeout=TIMEOUT_SECONDS) as response:
			return response.status, json.loads(response.read().decode('utf-8')), time.time() - start
	except urllib.error.HTTPError as e:
		return e.code, None, time.time() - start
	except Exception as e:  # Timeouts, connection errors, bad JSON
		return 'error: %s' % e, None, time.time() - start


def fetch_pages(base, query, pages):
	"""{'status', 'items', 'has_more', 'seconds'} for pages 1..pages, stopping early when there are no more items"""
	items, has_more, seconds = [], False, 0.0
	for page in range(1, pages + 1):
		path = '/json?q=' + urllib.parse.quote(query, safe='') + ('&page=%d' % page if page > 1 else '')
		status, data, s = fetch(base, path)
		seconds += s
		if status != 200 or data is None:
			return {'status': status, 'items': items, 'has_more': False, 'seconds': seconds}
		items += data['items']
		has_more = bool(data['has_more_items'])
		if not has_more:
			break
	return {'status': 200, 'items': items, 'has_more': has_more, 'seconds': seconds}


def new_oldest_time():
	"""The new app's oldest story time, e.g. 2026-09-05T05:18:10Z, from /status"""
	with urllib.request.urlopen(NEW_URL + '/status', timeout=TIMEOUT_SECONDS) as response:
		text = response.read().decode('utf-8')
	return re.search(r'oldest: (\S+)', text).group(1)


def posted_time(item):
	"""'Wed, 04 Nov 2026 05:19:32 GMT' -> '2026-11-04T05:19:32Z', comparable as a string"""
	t = time.strptime(item['date_posted'], '%a, %d %b %Y %H:%M:%S GMT')
	return time.strftime('%Y-%m-%dT%H:%M:%SZ', t)


def compare(old, new, oldest):
	"""Item sets of both sides within the window both cover, see the module doc"""
	old_ids = {item['id']: item for item in old['items']}
	new_ids = {item['id']: item for item in new['items']}
	if not old_ids and not new_ids:
		return {'old': {}, 'new': {}, 'hi': None, 'lo': None}
	# Newest id that both have seen: the newest item on each side, or no limit if a side has none
	hi = min(max(ids) for ids in (old_ids, new_ids) if ids)
	lo = max([min(ids) for (ids, side) in ((old_ids, old), (new_ids, new)) if ids and side['has_more']] or [0])
	def window(ids):
		return {
			i: item for (i, item) in ids.items()
			if lo <= i <= hi and posted_time(item) >= oldest
			}
	return {'old': window(old_ids), 'new': window(new_ids), 'hi': hi, 'lo': lo}


def snippet(item):
	text = item.get('title') or re.sub(r'<[^>]+>', ' ', item.get('body') or '')
	text = re.sub(r'\s+', ' ', text).strip()
	return text[:SNIPPET_LENGTH] + ('…' if len(text) > SNIPPET_LENGTH else '')


def fetch_hn(item_id):
	status, data, _ = fetch('', HN_ITEM_URL % item_id)
	return data if status == 200 else {'error': str(status)}


def hn_label(hn):
	"""The item's state on HN now, e.g. `hn 850p` or `hn dead`"""
	if hn is None:
		return 'hn ?'
	flags = [flag for flag in ('dead', 'deleted', 'error') if hn.get(flag)]
	score = ['%dp' % hn['score']] if 'score' in hn else []
	return 'hn ' + ' '.join(score + flags) if score or flags else 'hn ok'


def describe(item, hn):
	score = '' if item.get('score') is None else ' %dp' % item['score']
	return '%d %s%s %s [%s]: %s' % (item['id'], item['subtype'], score, posted_time(item)[:16], hn_label(hn), snippet(item))


def print_table(rows, right_aligned):
	widths = [min(max(len(row[i]) for row in rows), MAX_ALIGN_WIDTH) for i in range(len(rows[0]) - 1)]
	for row in rows:
		cells = [cell.rjust(w) if i < right_aligned else cell.ljust(w) for (i, (cell, w)) in enumerate(zip(row, widths))]
		print('  '.join(cells + [row[-1]]))


def main():
	parser = argparse.ArgumentParser(description='Compare old and new hnapp results for the top log queries.')
	parser.add_argument('input', help='top_queries.py --tabs output')
	parser.add_argument('--limit', type=int, default=300, help='number of queries to compare (0 = all)')
	parser.add_argument('--pages', type=int, default=1, help='pages to fetch per query (30 items each)')
	parser.add_argument('--save', help='save the responses to this directory')
	parser.add_argument('--load', help='read the responses from this directory instead of fetching')
	parser.add_argument('--details', type=int, default=8, help='differing items to list per query and side (0 = all)')
	args = parser.parse_args()

	queries = read_queries(args.input, args.limit)
	if args.load:
		with open(os.path.join(args.load, 'responses.json'), encoding='utf-8') as f:
			saved = json.load(f)
		oldest, responses = saved['oldest'], saved['responses']
	else:
		oldest = new_oldest_time()
		responses = {}
		pool = concurrent.futures.ThreadPoolExecutor(2)
		for n, (subs, reqs, query) in enumerate(queries, 1):
			old_future = pool.submit(fetch_pages, OLD_URL, query, args.pages)
			new_future = pool.submit(fetch_pages, NEW_URL, query, args.pages)
			responses[query] = {'old': old_future.result(), 'new': new_future.result()}
			if n % 25 == 0:
				print('%d / %d queries...' % (n, len(queries)), file=sys.stderr)
			time.sleep(DELAY_SECONDS)

	hn = saved.get('hn', {}) if args.load else {}
	missing = set()
	for (subs, reqs, query) in queries:
		r = responses.get(query)
		if r and r['old']['status'] == 200 and r['new']['status'] == 200:
			c = compare(r['old'], r['new'], oldest)
			missing |= {str(i) for i in c['old'].keys() ^ c['new'].keys()} - hn.keys()
	if missing:
		print('Looking up %d differing items on HN...' % len(missing), file=sys.stderr)
		with concurrent.futures.ThreadPoolExecutor(8) as hn_pool:
			for (i, data) in zip(sorted(missing), hn_pool.map(lambda i: fetch_hn(int(i)), sorted(missing))):
				hn[i] = data
	if args.save:
		os.makedirs(args.save, exist_ok=True)
		with open(os.path.join(args.save, 'responses.json'), 'w', encoding='utf-8') as f:
			json.dump({'oldest': oldest, 'responses': responses, 'hn': hn}, f)

	totals = {'queries': 0, 'same': 0, 'errors': 0, 'subs': 0, 'same_subs': 0, 'both': 0, 'only_old': 0, 'only_new': 0}
	score_diffs = []  # (old score - new score) for items found by both, stories only
	rows = [['subs', 'reqs', 'old', 'new', 'both', '-old', '+new', 'match', 'old_s', 'new_s', 'query']]
	details = []
	for (subs, reqs, query) in queries:
		if query not in responses:
			continue
		old, new = responses[query]['old'], responses[query]['new']
		totals['queries'] += 1
		totals['subs'] += subs
		label = query or '""'
		if old['status'] != 200 or new['status'] != 200:
			totals['errors'] += 1
			rows.append([str(subs), str(reqs), str(old['status']), str(new['status']), '', '', '', 'ERROR',
				'%.1f' % old['seconds'], '%.1f' % new['seconds'], label])
			continue
		c = compare(old, new, oldest)
		both = c['old'].keys() & c['new'].keys()
		only_old = sorted(c['old'].keys() - both, reverse=True)
		only_new = sorted(c['new'].keys() - both, reverse=True)
		for i in both:
			if c['old'][i].get('score') is not None and c['new'][i].get('score') is not None:
				score_diffs.append(c['old'][i]['score'] - c['new'][i]['score'])
		totals['both'] += len(both)
		totals['only_old'] += len(only_old)
		totals['only_new'] += len(only_new)
		if not only_old and not only_new:
			totals['same'] += 1
			totals['same_subs'] += subs
			continue
		union = len(both) + len(only_old) + len(only_new)
		rows.append([str(subs), str(reqs), str(len(c['old'])), str(len(c['new'])), str(len(both)),
			str(len(only_old)), str(len(only_new)), '%d%%' % (100 * len(both) / union),
			'%.1f' % old['seconds'], '%.1f' % new['seconds'], label])
		limit = args.details or None
		details.append((label, c, [c['old'][i] for i in only_old[:limit]], len(only_old),
			[c['new'][i] for i in only_new[:limit]], len(only_new)))

	t = totals
	compared = t['queries'] - t['errors']
	print('Old: %s, new: %s, new app keeps items since %s' % (OLD_URL, NEW_URL, oldest))
	print('Queries: %d (%d subscribers), errors: %d' % (t['queries'], t['subs'], t['errors']))
	print('Same items: %d of %d queries (%.1f%%), %d of %d subscribers (%.1f%%)' % (
		t['same'], compared, 100.0 * t['same'] / max(compared, 1), t['same_subs'], t['subs'],
		100.0 * t['same_subs'] / max(t['subs'], 1)))
	print('Items in the compared windows: both %d, only old %d, only new %d' % (t['both'], t['only_old'], t['only_new']))
	if score_diffs:
		score_diffs.sort()
		higher = sum(1 for d in score_diffs if d < 0)
		print('Scores of items in both: new higher for %d of %d (%.0f%%), median old - new: %d' % (
			higher, len(score_diffs), 100.0 * higher / len(score_diffs), score_diffs[len(score_diffs) // 2]))
	print('')
	print('Queries that differ (old, new: items in the window; -old: only old; +new: only new; old_s, new_s: seconds):')
	print_table(rows, right_aligned=10)
	for (label, c, olds, n_old, news, n_new) in details:
		print('')
		print('== %s  (window ids %s..%s)' % (label, c['lo'], c['hi']))
		for (sign, items, n) in (('-', olds, n_old), ('+', news, n_new)):
			for item in items:
				print('  %s %s' % (sign, describe(item, hn.get(str(item['id'])))))
			if n > len(items):
				print('  %s ... %d more' % (sign, n - len(items)))


if __name__ == '__main__':
	main()
