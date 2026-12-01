"""
الميزان (Al-Mizan): نموذج مرجعي لخوارزمية توزيع وترتيب لمنصة تدوين قصير مثل X.

كل قاعدة هنا موصوفة بالتفصيل في ALGORITHM.md في نفس المجلد.
الملف لا يعتمد على أي مكتبة خارجية. الاختبارات: python3 scenarios.py
"""

from __future__ import annotations

import math
import random
import statistics
from collections import defaultdict, deque
from dataclasses import dataclass, field

# ================================================================ الثوابت
# الحلقات وهيئة المحلفين
RING_BASE = 12                    # حجم الحلقة الأولى
RING_GROWTH = 5                   # كل حلقة أكبر من السابقة بخمسة أضعاف
MAX_RINGS = 6
BANDS = (0.2, 0.4, 0.6, 1.0)      # نسبة المجتمعات المهتمة الأقرب المسموح بها في كل حلقة
THETA_0, THETA_STEP = 0.15, 0.02  # عتبة القيمة الصافية، وتشددها مع كل حلقة
INTEREST_MIN = 0.05               # أدنى اهتمام بالموضوع ليكون الشخص محلفًا فيه

# قيمة ردود الفعل واقتصاد الظهور
STRONG, WEAK = 1.0, 0.5           # قوي: حفظ/متابعة/إرسال خاص. ضعيف: إعجاب/قراءة كاملة
HARM_PENALTY = 2.0                # وزن الضرر (كتم، "غير مقبول") من محلّف
REFUND = 2.5                      # كل وحدة قيمة تعيد 2.5 نقطة إلى الرصيد

# دين السياق
CONFUSION_LIMIT, CONFUSION_STEP = 0.25, 0.03

# جواز السفر الموضوعي (الرصيد والجودة)
R_MIN, R_MAX, CAP_DAYS = 5.0, 100.0, 3
PRIOR_N, PRIOR_R = 60.0, 0.10     # تمهيد مسبق يعادل 60 ظهورًا بقيمة صافية 0.10
R_LO, R_HI = -0.10, 0.40
HEAD_START_MAX = 0.15             # أقصى أفضلية تنتقل من موضوع إلى موضوع جديد
WINDOW = 1000                     # نافذة الجودة: آخر 1000 ظهور، لا آخر N يوم

# الحسابات الجديدة والمحلفون
NEWCOMER_DAYS, NEWCOMER_REFILL = 14, 12.0
JUROR_MIN_AGE, JUROR_DAILY_CAP = 14, 8
COI_DAYS = 30                     # تعارض مصالح: أي تفاعل مع الكاتب خلال 30 يومًا
FAN_MIN_SEEN, FAN_MIN_RATE, FAN_GAP = 8, 0.6, 0.35   # تعارض المصالح المكتسب (نادي المعجبين)
INDISCRIMINATE_RATE, INDISCRIMINATE_W = 0.6, 0.3
MIRROR_MIN_SEEN, MIRROR_FLOOR = 5, 0.1
SENSITIVE = frozenset({"health", "politics"})
WITNESS_SHARE, WITNESS_W, WITNESS_MIN = 0.2, 2.0, 3

# التعديل والتصحيح ومفتاح البيت
EDIT_TOLERANCE = 0.15
CORRECTION_COI_DAYS, CORRECTION_PAIR_LIMIT = 90, 2
HOME_SAMPLE, HOME_MIN_FOLLOWERS, HOME_FLOOR, HOME_Z = 50, 200, 0.12, 4.0


# ================================================================ البيانات
@dataclass
class User:
    uid: int
    cluster: int                    # المجتمع الصغير (من رسم التفاعلات)
    age_days: int
    interests: dict                 # الموضوع -> وزن الاهتمام
    stance: int = 0                 # للمحاكاة فقط: موقفه في المواضيع الخلافية
    volunteer: bool = False         # "مكتشف": يقبل تقييم منشورات الحسابات الجديدة
    bot_owner: int | None = None    # للمحاكاة فقط: حساب وهمي يملكه مهاجم
    jury_today: int = 0
    jury_items: int = 0
    jury_pos: int = 0
    harm_by_side: dict = field(default_factory=lambda: {1: [0, 0], -1: [0, 0]})
    corrected_authors: dict = field(default_factory=lambda: defaultdict(set))
    witness: set = field(default_factory=set)


@dataclass
class Passport:
    """جواز السفر الموضوعي: رصيد وسجل جودة لكل (كاتب، موضوع)."""
    budget: float
    prior: float
    window: deque = field(default_factory=deque)
    n: float = 0.0
    value: float = 0.0
    harm: float = 0.0

    def record(self, n, value, harm):
        """يحتفظ بآخر WINDOW ظهور بالضبط؛ أقدم سجل يُقص بالنسبة والتناسب لا يُحذف كاملًا."""
        self.window.append([n, value, harm])
        self.n += n
        self.value += value
        self.harm += harm
        while self.n > WINDOW:
            excess = self.n - WINDOW
            old = self.window[0]
            if old[0] <= excess:
                self.window.popleft()
                self.n -= old[0]
                self.value -= old[1]
                self.harm -= old[2]
            else:
                share = excess / old[0]
                cut_v, cut_h = old[1] * share, old[2] * share
                old[0] -= excess
                old[1] -= cut_v
                old[2] -= cut_h
                self.n -= excess
                self.value -= cut_v
                self.harm -= cut_h

    def quality(self):
        """القيمة الصافية لكل ظهور، ممهدة بتمهيد مسبق."""
        return (self.value - HARM_PENALTY * self.harm + PRIOR_N * self.prior) / (self.n + PRIOR_N)

    def refill(self):
        share = (self.quality() - R_LO) / (R_HI - R_LO)
        return R_MIN + (R_MAX - R_MIN) * min(1.0, max(0.0, share))


@dataclass
class Post:
    pid: int
    author: int                     # الكفيل: صاحب المنشور أو صاحب الاقتباس
    topic: str
    profile: dict                   # للمحاكاة فقط: كيف يتفاعل الناس مع المحتوى
    origin: int                     # مجتمع المنشأ
    quoted: int | None = None
    ring: int = -1                  # آخر حلقة اجتازها (-1: لم يتجاوز المتابعين)
    status: str = "new"             # new / expanding / stopped / paused / deleted
    stop_reason: str = ""
    stranger_views: int = 0
    harm_charged: float = 0.0
    projected_cost: float = 1.0
    correction_attached: bool = False
    humility: bool = False
    context_attached: bool = False
    retrial_used: bool = False
    version: int = 0
    jurors_seen: set = field(default_factory=set)
    public_counts: dict = field(default_factory=lambda: defaultdict(int))
    log: list = field(default_factory=list)


@dataclass
class RingResult:
    k: int
    ran: bool
    reason: str = ""
    n: int = 0
    net_a: float = 0.0
    net_b: float = 0.0
    net_pooled: float = 0.0
    confusion: float = 0.0
    cost: float = 0.0
    passed: bool = False
    context_ok: bool = True
    jurors: list = field(default_factory=list)


# ================================================================ دوال صافية
def ring_size(k):
    return RING_BASE * RING_GROWTH ** k


def verdict(net_a, net_b, net_pooled, k):
    """توافق التوأمين: المجموع يتجاوز العتبة، وكل نصف يتجاوز نصفها."""
    theta = THETA_0 + THETA_STEP * k
    return net_pooled >= theta and min(net_a, net_b) >= theta / 2


def context_limit(k):
    return CONFUSION_LIMIT - CONFUSION_STEP * k


def distance(a, b):
    dot = sum(a[t] * b[t] for t in a)
    norm = math.sqrt(sum(v * v for v in a.values())) * math.sqrt(sum(v * v for v in b.values()))
    return max(0.0, 1.0 - dot / norm)


def freshness(active_minutes_since, hours_since, kind="normal", half_life_minutes=45.0):
    """الساعة الحاضرة: المنشور يشيخ بدقائق استخدامك أنت، مع سقف زمني حسب نوعه."""
    usage = 0.5 ** (active_minutes_since / half_life_minutes)
    wall = {"news": 0.5 ** (hours_since / 12),
            "normal": 0.5 ** (hours_since / 72),
            "evergreen": 1.0}[kind]
    return usage * wall


def feed_score(relevance, value, fresh, same_author_shown=0, same_topic_recent=0):
    """ترتيب الخلاصة: الصلة × القيمة المقاسة × الحداثة × التنويع."""
    return relevance * max(0.0, value) * fresh * 0.6 ** same_author_shown * 0.8 ** same_topic_recent


def rank_replies(author_cluster, replies, dist, baseline_per_hour, top=5, far=0.6):
    """
    برلمان الردود: مقعد واحد لكل مجتمع في الردود الظاهرة.
    عند "موجة" من مجتمعات بعيدة، تتقاسم المجتمعات البعيدة كلها مقعدًا واحدًا.
    replies: قواميس فيها cluster و value و minute و accepted (اختياري).
    """
    if not replies:
        return [], False, {}
    now = max(r["minute"] for r in replies)

    def is_far(r):
        return dist[author_cluster][r["cluster"]] > far

    recent = [r for r in replies if r["minute"] > now - 60]
    far_recent = [r for r in recent if is_far(r)]
    wave = len(recent) > 5 * baseline_per_hour and len(far_recent) > 0.6 * len(recent)
    ordered = sorted(replies, key=lambda r: (not r.get("accepted", False), -r["value"]))
    shown, seats, wave_seat_used = [], set(), False
    for r in ordered:
        if len(shown) >= top:
            break
        if r["cluster"] in seats:
            continue
        if wave and is_far(r):
            if wave_seat_used:
                continue
            wave_seat_used = True
        shown.append(r)
        seats.add(r["cluster"])
    collapsed = defaultdict(int)
    if wave:
        shown_ids = {id(r) for r in shown}
        for r in replies:
            if is_far(r) and id(r) not in shown_ids:
                collapsed[r["cluster"]] += 1
    return shown, wave, dict(collapsed)


def trend_score(posts, template_limit=0.7, min_age=14):
    """
    المنابع المستقلة: عدد المجتمعات التي فيها منشور واحد على الأقل كتبه صاحبه
    قبل أن يرى أي منشور عن الحدث، وليس مشتقًا ولا منسوخًا ولا من حساب جديد.
    """
    clusters = set()
    for p in posts:
        independent = (not p["exposed"] and not p["derived"]
                       and p["template_sim"] < template_limit and p["author_age"] >= min_age)
        if independent:
            clusters.add(p["cluster"])
    return len(clusters)


# ================================================================ المنصة
class Platform:
    def __init__(self, users, cluster_vectors, seed=0, mirror=True, repay_context=True):
        self.rng = random.Random(seed)
        self.users = {u.uid: u for u in users}
        self.by_cluster = defaultdict(list)
        for u in users:
            self.by_cluster[u.cluster].append(u.uid)
        self.vec = cluster_vectors
        self.dist = {a: {b: distance(cluster_vectors[a], cluster_vectors[b]) for b in cluster_vectors}
                     for a in cluster_vectors}
        self.mirror = mirror
        self.repay_context = repay_context
        self.followers = defaultdict(set)
        self.last_interaction = {}
        self.passports = {}
        self.review_queue = []
        self.home_history = defaultdict(list)
        self.locks_today = defaultdict(int)
        self.security_check = set()
        self.pair_corrections = defaultdict(int)
        self.fan_stats = defaultdict(lambda: [0, 0])     # (كاتب، مجتمع) -> [إيجابي، عدد]
        self.author_jury = defaultdict(lambda: [0, 0])   # كاتب -> [إيجابي، عدد]
        self.day = 0
        self._pid = 0
        self._interested_cache = {}

    # ------------------------------------------------------------ أساسيات
    def new_post(self, author, topic, profile, quoted=None):
        self._pid += 1
        return Post(self._pid, author, topic, dict(profile), self.users[author].cluster, quoted)

    def interact(self, a, b):
        self.last_interaction[(a, b)] = self.day
        self.last_interaction[(b, a)] = self.day

    def interacted_within(self, a, b, days):
        last = self.last_interaction.get((a, b))
        return last is not None and self.day - last <= days

    def new_day(self, days=1):
        for _ in range(days):
            self.day += 1
            for (author, _), pp in self.passports.items():
                r = self._refill_amount(author, pp)
                pp.budget = min(pp.budget + r, CAP_DAYS * r)
            for u in self.users.values():
                u.jury_today = 0
                u.age_days += 1
            self.locks_today.clear()

    def organic(self, uid, post, kind):
        """تفاعل من شخص جاء بنفسه (متابع، بحث، رابط، اقتباس): يُعرض عدده فقط ولا يغير الانتشار."""
        post.public_counts[kind] += 1

    # ------------------------------------------------------------ جواز السفر الموضوعي
    def passport(self, author, topic):
        pp = self.passports.get((author, topic))
        if pp is None:
            best = max((p.quality() for (a, _), p in self.passports.items() if a == author),
                       default=PRIOR_R)
            prior = min(HEAD_START_MAX, PRIOR_R + 0.1 * max(0.0, best - PRIOR_R))
            pp = Passport(budget=0.0, prior=prior)
            pp.budget = self._refill_amount(author, pp)
            self.passports[(author, topic)] = pp
        return pp

    def _refill_amount(self, author, pp):
        if self.users[author].age_days < NEWCOMER_DAYS:
            return NEWCOMER_REFILL
        return pp.refill()

    # ------------------------------------------------------------ هيئة المحلفين
    def _interested(self, topic):
        if topic not in self._interested_cache:
            self._interested_cache[topic] = [c for c, v in self.vec.items()
                                             if v.get(topic, 0) >= INTEREST_MIN]
        return self._interested_cache[topic]

    def _eligible(self, uid, post, newcomer):
        u = self.users[uid]
        return (uid != post.author
                and u.age_days >= JUROR_MIN_AGE
                and u.jury_today < JUROR_DAILY_CAP
                and uid not in post.jurors_seen
                and uid not in self.followers[post.author]
                and not self.interacted_within(uid, post.author, COI_DAYS)
                and u.interests.get(post.topic, 0) >= INTEREST_MIN
                and (u.volunteer or not newcomer))

    def fan_club(self, author, cluster):
        """
        تعارض المصالح المكتسب: مجتمع يمدح هذا الكاتب أكثر بكثير من بقية المجتمعات
        هو نادي معجبين لا هيئة محايدة، فيُستبعد من محلفي هذا الكاتب.
        """
        pos_c, n_c = self.fan_stats.get((author, cluster), (0, 0))
        pos_all, n_all = self.author_jury.get(author, (0, 0))
        n_rest = n_all - n_c
        if n_c < FAN_MIN_SEEN or n_rest < 20:
            return False
        p_c = pos_c / n_c
        return p_c >= FAN_MIN_RATE and p_c - (pos_all - pos_c) / n_rest >= FAN_GAP

    def select_jury(self, post, k):
        """يختار نصفين من مجتمعات متناوبة بالمسافة، بحد أقصى للمقاعد لكل مجتمع."""
        newcomer = self.users[post.author].age_days < NEWCOMER_DAYS
        clusters = sorted((c for c in self._interested(post.topic) if not self.fan_club(post.author, c)),
                          key=lambda c: self.dist[post.origin][c])
        if k >= len(BANDS) - 1:
            size = len(clusters)
        else:
            size = max(min(len(clusters), RING_BASE), math.ceil(BANDS[k] * len(clusters)))
        band = clusters[:size]
        need = ring_size(k) // 2
        witness_seats = int(WITNESS_SHARE * need) if (post.topic in SENSITIVE and k >= 2) else 0
        halves = []
        for group in (band[0::2], band[1::2]):
            cap = max(1, math.ceil(need / max(1, len(group))))
            seats = defaultdict(int)
            chosen, chosen_set = [], set()

            def take(uid, c, chosen=chosen, chosen_set=chosen_set, seats=seats):
                chosen.append(uid)
                chosen_set.add(uid)
                seats[c] += 1

            if witness_seats:   # مقاعد محجوزة لشهود الخبرة في المواضيع الحساسة
                for c in group:
                    for uid in self.by_cluster[c]:
                        if len(chosen) >= witness_seats or seats[c] >= cap:
                            break
                        if post.topic in self.users[uid].witness and self._eligible(uid, post, newcomer):
                            take(uid, c)
            pools = {c: self.rng.sample(self.by_cluster[c], len(self.by_cluster[c])) for c in group}
            cursor = dict.fromkeys(group, 0)
            progress = True
            while len(chosen) < need and progress:
                progress = False
                for c in group:
                    if len(chosen) >= need:
                        break
                    if seats[c] >= cap:
                        continue
                    pool = pools[c]
                    while cursor[c] < len(pool):
                        uid = pool[cursor[c]]
                        cursor[c] += 1
                        if uid not in chosen_set and self._eligible(uid, post, newcomer):
                            take(uid, c)
                            progress = True
                            break
            halves.append(chosen)
        return halves

    def _weight(self, u, post):
        w = 1.0
        if u.jury_items >= 20 and u.jury_pos / u.jury_items > INDISCRIMINATE_RATE:
            w *= INDISCRIMINATE_W          # من يمدح كل شيء لا يحمل رأيه معلومة
        if post.topic in u.witness:
            w *= WITNESS_W
        return w

    def _harm_weight(self, u, post):
        """اختبار المرآة: من يبلّغ عن طرف واحد فقط في الموضوع الخلافي يقل وزن بلاغه."""
        side = post.profile.get("stance", 0)
        if not self.mirror or side == 0:
            return 1.0
        harm_same, seen_same = u.harm_by_side[side]
        harm_other, seen_other = u.harm_by_side[-side]
        if seen_same < MIRROR_MIN_SEEN or seen_other < MIRROR_MIN_SEEN:
            return 1.0
        rate_same, rate_other = harm_same / seen_same, harm_other / seen_other
        if rate_same + rate_other == 0:
            return 1.0
        return max(MIRROR_FLOOR, 1.0 - abs(rate_same - rate_other) / (rate_same + rate_other))

    # ------------------------------------------------------------ الحلقة
    def run_ring(self, post, k, react, extra_fee=0.0):
        pp = self.passport(post.author, post.topic)
        n_target = ring_size(k)
        required = (n_target if k == 0 else n_target * max(0.0, post.projected_cost)) + extra_fee
        if pp.budget < 0 or pp.budget < required:
            return RingResult(k, False, "budget")
        half_a, half_b = self.select_jury(post, k)
        if min(len(half_a), len(half_b)) < max(4, n_target // 4):
            return RingResult(k, False, "exhausted")
        pp.budget -= extra_fee
        side = post.profile.get("stance", 0)
        stats = []
        for half in (half_a, half_b):
            w_sum = value = harm = confused = 0.0
            for uid in half:
                u = self.users[uid]
                u.jury_today += 1
                u.jury_items += 1
                post.jurors_seen.add(uid)
                w = self._weight(u, post)
                hw = self._harm_weight(u, post)
                out = react(u, post, self.dist[post.origin][u.cluster])
                w_sum += w
                if out == "strong":
                    value += w * STRONG
                    u.jury_pos += 1
                elif out == "weak":
                    value += w * WEAK
                    u.jury_pos += 1
                elif out == "harm":
                    harm += w * hw
                elif out == "confused":
                    confused += w
                positive = out in ("strong", "weak")
                for stat in (self.fan_stats[(post.author, u.cluster)], self.author_jury[post.author]):
                    stat[0] += positive
                    stat[1] += 1
                if side:
                    record = u.harm_by_side[side]
                    record[1] += 1
                    record[0] += out == "harm"
            stats.append((w_sum, value, harm, confused))
        (wa, va, ha, ca), (wb, vb, hb, cb) = stats
        w_all, v_all, h_all = wa + wb, va + vb, ha + hb
        gross = len(half_a) + len(half_b)
        humility = 0.5 if post.humility else 1.0     # التواضع يخفف الخصم المالي فقط، لا الحكم
        penalty = HARM_PENALTY * h_all * humility
        cost = gross - REFUND * v_all + penalty
        pp.budget -= cost
        pp.record(gross, v_all, h_all * humility)
        post.harm_charged += penalty
        post.stranger_views += gross
        post.projected_cost = cost / gross
        res = RingResult(k, True, n=gross, cost=cost, jurors=half_a + half_b)
        res.net_a = (va - HARM_PENALTY * ha) / wa
        res.net_b = (vb - HARM_PENALTY * hb) / wb
        res.net_pooled = (v_all - HARM_PENALTY * h_all) / w_all
        res.confusion = (ca + cb) / w_all
        res.passed = verdict(res.net_a, res.net_b, res.net_pooled, k)
        res.context_ok = res.confusion <= context_limit(k)
        return res

    def distribute(self, post, react):
        if post.status in ("deleted", "paused"):
            return post
        post.status = "expanding"
        k = post.ring + 1
        while k < MAX_RINGS:
            res = self.run_ring(post, k, react)
            post.log.append(res)
            if not res.ran:
                return self._stop(post, res.reason)
            if res.passed and res.context_ok:
                post.ring = k
                k += 1
                continue
            if res.passed and self.repay_context and not post.context_attached:
                post.context_attached = True   # سداد دين السياق: يُرفق السياق وتُعاد الحلقة نفسها
                continue
            return self._stop(post, "context" if res.passed else "jury")
        return self._stop(post, "max_ring")

    @staticmethod
    def _stop(post, reason):
        post.status, post.stop_reason = "stopped", reason
        return post

    # ------------------------------------------------------------ سلامة السجل
    def retrial(self, post, react):
        """إعادة المحاكمة: مرة واحدة لكل منشور، بهيئة جديدة كليًا، وبرسوم مضاعفة."""
        if post.status != "stopped" or post.stop_reason != "jury" or post.retrial_used:
            return False
        post.retrial_used = True
        k = post.ring + 1
        res = self.run_ring(post, k, react, extra_fee=ring_size(k))
        post.log.append(res)
        if res.ran and res.passed and res.context_ok:
            post.ring = k
            self.distribute(post, react)
            return True
        return False

    def edit(self, post, react, new_profile=None, semantic_change=0.0, link_changed=False):
        """التعديل الجوهري (أو تغيير الرابط) يعيد المنشور إلى الصفر أمام هيئة جديدة."""
        post.version += 1
        if semantic_change <= EDIT_TOLERANCE and not link_changed:
            return False
        if new_profile is not None:
            post.profile = dict(new_profile)
        post.ring, post.status, post.stop_reason = -1, "new", ""
        post.context_attached = post.retrial_used = False
        self.distribute(post, react)
        return True

    def delete(self, post):
        post.status = "deleted"            # السجل لا يُمحى: لا يُرد أي خصم

    def report(self, uid, post):
        """بلاغ من شخص لم يُدعَ محلفًا: يذهب للمراجعة البشرية فقط ولا يمس الرصيد."""
        if uid in post.jurors_seen:
            return "jury"
        self.review_queue.append((uid, post.pid))
        return "review"

    def quote(self, quoter, original, profile, react):
        """الاقتباس منشور جديد كفيله المقتبِس: صاحب الأصل لا يدفع ولا يُحاسب عليه."""
        q = self.new_post(quoter, original.topic, profile, quoted=original.pid)
        self.distribute(q, react)
        return q

    # ------------------------------------------------------------ التصحيح والتواضع
    def accept_correction(self, post, corrector):
        author, fixer = self.users[post.author], self.users[corrector]
        pair = (min(author.uid, fixer.uid), max(author.uid, fixer.uid))
        post.correction_attached = True   # التصحيح يُرفق بالمنشور في كل ظهور قادم مهما كان
        independent = (author.cluster != fixer.cluster
                       and not self.interacted_within(author.uid, fixer.uid, CORRECTION_COI_DAYS)
                       and self.pair_corrections[pair] < CORRECTION_PAIR_LIMIT)
        if not independent or post.humility:
            return 0.0, 0.0
        self.pair_corrections[pair] += 1
        post.humility = True
        refund = 0.5 * post.harm_charged
        self.passport(post.author, post.topic).budget += refund
        post.harm_charged -= refund
        credit = 0.0
        if post.ring >= 0:                # المنشور انتشر فعلًا خارج حلقة التجربة
            credit = min(20.0, 2.0 + 0.02 * post.stranger_views)
            self.passport(corrector, post.topic).budget += credit
            fixer.corrected_authors[post.topic].add(post.author)
            if len(fixer.corrected_authors[post.topic]) >= WITNESS_MIN:
                fixer.witness.add(post.topic)
        return refund, credit

    # ------------------------------------------------------------ مفتاح البيت
    def home_threshold(self, author):
        hist = self.home_history[author]
        if len(self.followers[author]) < HOME_MIN_FOLLOWERS or len(hist) < 10:
            return None
        sd = max(statistics.pstdev(hist), 0.01)
        return max(HOME_FLOOR, statistics.fmean(hist) + HOME_Z * sd)

    def home_key(self, post, negatives, seen=HOME_SAMPLE):
        """
        أول 50 ظهورًا عند المتابعين: إذا رفضوا المنشور بشكل شاذ عن عادتهم مع هذا الحساب
        يتوقف الانتشار للغرباء مؤقتًا (لا عقوبة). قفلان في يوم واحد = تحقق أمني من الحساب.
        """
        rate = negatives / seen
        threshold = self.home_threshold(post.author)
        locked = threshold is not None and rate > threshold
        if locked:
            post.status, post.stop_reason = "paused", "home_key"
            self.locks_today[post.author] += 1
            if self.locks_today[post.author] >= 2:
                self.security_check.add(post.author)
        else:
            hist = self.home_history[post.author]
            hist.append(rate)
            del hist[:-30]
        return locked
