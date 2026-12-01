"""
سيناريوهات اختبار خوارزمية الميزان.
كل سيناريو حالة يجب أن تتوقعها الخوارزمية، مع شرط نجاح صريح.

التشغيل: python3 scenarios.py
"""

import random
import sys
from collections import Counter

import mizan as m

TOPICS = ["tech", "sports", "health", "cooking", "politics", "art"]
GOOD = dict(strong=0.30, weak=0.25, harm=0.01)
AVERAGE = dict(strong=0.06, weak=0.18, harm=0.03)
SPAM = dict(strong=0.01, weak=0.03, harm=0.35)
BORDERLINE = dict(strong=0.20, weak=0.22, harm=0.01)
OFFSET = 0   # إزاحة البذور العشوائية: python3 scenarios.py 3


# ================================================================ العالم المُحاكى
def make_world(seed, n_users=10000, n_clusters=120, mirror=True, repay_context=True):
    """10,000 مستخدم في 120 مجتمعًا، لكل مجتمع موضوع رئيسي وموضوع ثانوي."""
    seed += OFFSET
    rng = random.Random(seed)
    vectors, stance = {}, {}
    for c in range(n_clusters):
        primary = TOPICS[c % len(TOPICS)]
        secondary = rng.choice([t for t in TOPICS if t != primary])
        v = dict.fromkeys(TOPICS, 0.0375)
        v[primary], v[secondary] = 0.6, 0.25
        vectors[c] = v
        political = "politics" in (primary, secondary)
        stance[c] = (1 if (c // len(TOPICS)) % 2 == 0 else -1) if political else 0
    users = []
    for uid in range(n_users):
        c = rng.randrange(n_clusters)
        users.append(m.User(uid, c, rng.randint(30, 2000), vectors[c], stance[c], rng.random() < 0.15))
    world = m.Platform(users, vectors, seed=seed, mirror=mirror, repay_context=repay_context)
    chance = random.Random(seed + 7).random

    def react(u, post, d):
        p = post.profile
        if u.bot_owner is not None and u.bot_owner == post.author:
            return "strong"
        insider = p.get("insider", 0.0) * (0.5 if post.context_attached else 1.0)
        if chance() < insider * d:
            return "confused"
        harm, strong = p["harm"], p["strong"] * (1 - 0.5 * d)
        side = p.get("stance", 0)
        if side and u.stance == -side:
            harm += p.get("opposite_harm", 0.0)
            strong *= 0.2
        if chance() < harm:
            return "harm"
        x = chance()
        if x < strong:
            return "strong"
        return "weak" if x < strong + p["weak"] else "neutral"

    return world, react, rng


def author_in(world, topic, rng, exclude=()):
    pool = [u.uid for u in world.users.values()
            if world.vec[u.cluster][topic] == 0.6 and u.uid not in exclude]
    return rng.choice(pool)


def publish_days(world, react, author, topic, profile, days, per_day):
    daily = []
    for _ in range(days):
        world.new_day()
        views = 0
        for _ in range(per_day):
            post = world.new_post(author, topic, profile)
            world.distribute(post, react)
            views += post.stranger_views
        daily.append(views)
    return daily


def avg(xs):
    xs = list(xs)
    return sum(xs) / len(xs) if xs else 0.0


# ================================================================ السيناريوهات
def s01_quality():
    world, react, rng = make_world(1)
    rows, used = {}, set()
    for label, profile in (("ممتاز", GOOD), ("عادي", AVERAGE), ("سبام", SPAM)):
        a = author_in(world, "tech", rng, used)
        used.add(a)
        daily = publish_days(world, react, a, "tech", profile, days=20, per_day=5)
        rows[label] = (avg(daily[:7]), avg(daily[-7:]), world.passport(a, "tech").quality())
    lines = [f"{k}: أول أسبوع {v[0]:.0f} ظهورًا للغرباء يوميًا، آخر أسبوع {v[1]:.0f}، الجودة {v[2]:+.2f}"
             for k, v in rows.items()]
    good, normal, spam = rows["ممتاز"][1], rows["عادي"][1], rows["سبام"][1]
    return "الجودة تصنع الانتشار، والسبام يخنق نفسه", lines, good > 5 * normal and normal > 3 * spam


def s02_twin():
    world, react, rng = make_world(2)
    a = author_in(world, "tech", rng)
    pp = world.passport(a, "tech")
    rates = {}
    for label, profile in (("عادي", AVERAGE), ("ممتاز", GOOD)):
        pooled = twin = 0
        trials = 500
        for i in range(trials):
            if i % 60 == 0:
                world.new_day()
            pp.budget = 1e9
            res = world.run_ring(world.new_post(a, "tech", profile), 0, react)
            pooled += res.net_pooled >= m.THETA_0
            twin += res.passed
        rates[label] = (pooled / trials, twin / trials)
    # حالة مصطنعة: نصف أسير يمدح كل شيء (+1.0) ونصف نزيه يرى سبامًا (-0.6)
    pooled_net = (1.0 - 0.6) / 2
    blocked = pooled_net >= m.THETA_0 and not m.verdict(1.0, -0.6, pooled_net, 0)
    lines = [f"محتوى عادي يجتاز الحلقة الأولى بالحظ: {rates['عادي'][0]:.0%} بالمجموع وحده، "
             f"{rates['عادي'][1]:.0%} بتوافق التوأمين",
             f"محتوى ممتاز يجتازها: {rates['ممتاز'][0]:.0%} بالمجموع وحده، {rates['ممتاز'][1]:.0%} بتوافق التوأمين",
             f"نصف أسير + نصف نزيه: المجموع وحده يمرره ({pooled_net:.2f} ≥ {m.THETA_0})، "
             f"توافق التوأمين {'يوقفه' if blocked else 'يمرره'}"]
    ok = rates["عادي"][1] <= rates["عادي"][0] and rates["ممتاز"][1] >= 0.8 and blocked
    return "توافق التوأمين: لا يمر منشور برأي نصف واحد", lines, ok


def s03_pod():
    world, react, rng = make_world(3)
    author = author_in(world, "tech", rng)
    pod = [u for u in world.by_cluster[world.users[author].cluster] if u != author][:30]
    control = author_in(world, "tech", rng, exclude=set(pod) | {author})
    for member in pod:
        world.followers[author].add(member)
        world.followers[member].add(author)
    pod_views, control_views, pod_seats = [], [], 0
    for _ in range(10):
        world.new_day()
        for member in pod:
            world.interact(member, author)
        for a, sink in ((author, pod_views), (control, control_views)):
            for _ in range(5):
                post = world.new_post(a, "tech", AVERAGE)
                if a == author:
                    for member in pod:
                        world.organic(member, post, "like")
                world.distribute(post, react)
                sink.append(post.stranger_views)
                if a == author:
                    pod_seats += len(post.jurors_seen & set(pod))
    ratio = avg(pod_views) / max(1e-9, avg(control_views))
    lines = [f"كل منشور حصل على 30 إعجابًا من المجموعة (تظهر في العداد فقط)",
             f"مقاعد أعضاء المجموعة في هيئات محلفي صاحبهم: {pod_seats}",
             f"انتشار عضو المجموعة مقابل حساب عادي مماثل: {ratio:.2f}×"]
    return "مجموعات الإعجاب المتبادل بلا أثر", lines, pod_seats == 0 and ratio < 1.5


def s04_brigade():
    world, react, rng = make_world(4)
    a = author_in(world, "tech", rng)
    post = world.new_post(a, "tech", GOOD)
    world.distribute(post, react)
    pp = world.passport(a, "tech")
    before = (pp.budget, pp.quality(), post.status, post.ring)
    mob = rng.sample([u for u in world.users if u not in post.jurors_seen], 500)
    results = Counter(world.report(u, post) for u in mob)
    after = (pp.budget, pp.quality(), post.status, post.ring)
    lines = [f"500 بلاغ جماعي ذهبت إلى طابور المراجعة: {results['review']}",
             f"الرصيد والجودة والحلقة قبل البلاغات وبعدها متطابقة: {'نعم' if before == after else 'لا'}"]
    return "البلاغات الجماعية لا تمس الانتشار", lines, before == after and results["review"] == 500


def s05_bots():
    lines, ok = [], True
    # (أ) مزرعة حسابات وهمية كاملة داخل مجتمع واحد تمدح كل ما ينشره صاحبها
    for label, profile, seed in (("سبام", SPAM, 5), ("محتوى عادي", AVERAGE, 55)):
        rates, bot_seats, flagged = {}, 0, False
        for farm in (False, True):
            world, react, rng = make_world(seed)
            attacker = author_in(world, "tech", rng)
            farm_cluster = world.users[attacker].cluster
            if farm:
                for uid in world.by_cluster[farm_cluster]:
                    if uid != attacker:
                        world.users[uid].bot_owner = attacker
            pp = world.passport(attacker, "tech")
            passes = 0
            for i in range(400):
                if i % 50 == 0:
                    world.new_day()
                pp.budget = 1e9
                res = world.run_ring(world.new_post(attacker, "tech", profile), 0, react)
                passes += res.passed
                if farm:
                    bot_seats += sum(1 for j in res.jurors if world.users[j].bot_owner == attacker)
            rates[farm] = passes / 400
            if farm:
                flagged = world.fan_club(attacker, farm_cluster)
        lines.append(f"{label}: يجتاز الحلقة الأولى {rates[False]:.0%} بدون مزرعة و{rates[True]:.0%} مع مزرعة "
                     f"في مجتمع واحد (أخذت {bot_seats} مقعدًا في 400 هيئة، ثم صُنّفت نادي معجبين: "
                     f"{'نعم' if flagged else 'لا'})")
        ok &= flagged and rates[True] - rates[False] <= 0.05

    # (ب) حسابات وهمية موزعة على كل المجتمعات بنسبة f، تمدح سبام صاحبها
    for f in (0.1, 0.3, 0.5):
        world, react, rng = make_world(5)
        attacker = author_in(world, "tech", rng)
        for uid, u in world.users.items():
            if uid != attacker and rng.random() < f:
                u.bot_owner = attacker
        pp = world.passport(attacker, "tech")
        ring0 = ring1 = 0
        views = []
        for i in range(200):
            if i % 25 == 0:
                world.new_day()
            pp.budget = 1e9
            post = world.new_post(attacker, "tech", SPAM)
            world.distribute(post, react)
            ring0 += post.ring >= 0
            ring1 += post.ring >= 1
            views.append(post.stranger_views)
        lines.append(f"حسابات وهمية تملك {f:.0%} من كل مجتمع: السبام اجتاز الحلقة الأولى {ring0 / 200:.1%} "
                     f"والثانية {ring1 / 200:.1%}، ووصل في المتوسط لـ {avg(views):.0f} غريبًا")
        if f <= 0.3:
            ok &= ring1 / 200 <= 0.01
    return "مزارع الحسابات الوهمية: مقعد واحد ثم الإقصاء", lines, ok


def s06_mirror():
    out = {}
    for mirror in (True, False):
        world, react, rng = make_world(6, mirror=mirror)
        political = [u.uid for u in world.users.values() if u.stance != 0]
        for i in range(6000):        # معايرة: كل طرف يبلّغ عن نصف منشورات الطرف الآخر
            if i % 500 == 0:
                world.new_day()
            a = rng.choice(political)
            prof = dict(strong=0.2, weak=0.2, harm=0.02, opposite_harm=0.5, stance=world.users[a].stance)
            world.passport(a, "politics").budget = 1e9
            world.run_ring(world.new_post(a, "politics", prof), 0, react)
        # كاتب من مجتمع سياسي رئيسي: محلفوه لديهم سجل كافٍ لاختبار المرآة
        author = rng.choice([u for u in political if world.users[u].stance == 1
                             and world.vec[world.users[u].cluster]["politics"] == 0.6])
        unpopular = dict(strong=0.25, weak=0.2, harm=0.02, opposite_harm=0.5, stance=1)
        harm = views = 0.0
        rings = []
        for i in range(60):            # رصيد مفتوح لعزل أثر الرصيد عن أثر المرآة
            if i % 10 == 0:
                world.new_day()
            world.passport(author, "politics").budget = 1e9
            post = world.new_post(author, "politics", unpopular)
            world.distribute(post, react)
            harm += post.harm_charged
            views += post.stranger_views
            rings.append(post.ring)
        spammer = rng.choice([u for u in political if u != author])
        spam_harm = spam_views = 0.0
        for _ in range(100):           # سبام لا ينتمي لأي طرف، برصيد مفتوح لعزل أثر الرصيد
            world.passport(spammer, "politics").budget = 1e9
            spam = world.new_post(spammer, "politics", SPAM)
            world.run_ring(spam, 0, react)
            spam_harm += spam.harm_charged
            spam_views += spam.stranger_views
        out[mirror] = (harm / max(1.0, views), avg(rings), spam_harm / spam_views)
    on, off = out[True], out[False]
    lines = [f"رأي غير شعبي بدون اختبار المرآة: خصم ضرر {off[0]:.2f} لكل ظهور، ومتوسط آخر حلقة {off[1]:+.2f}",
             f"رأي غير شعبي مع اختبار المرآة: خصم ضرر {on[0]:.2f} لكل ظهور، ومتوسط آخر حلقة {on[1]:+.2f}",
             f"سبام سياسي: خصم ضرر لكل ظهور {off[2]:.2f} بدونه و{on[2]:.2f} معه (العقاب باقٍ)"]
    ok = on[0] < 0.5 * off[0] and on[1] > off[1] and abs(on[2] - off[2]) <= 0.15 * off[2]
    return "اختبار المرآة: الخلاف ليس ضررًا", lines, ok


def s07_context():
    rows = {}
    cases = (("نكتة داخلية بدون سداد السياق", dict(GOOD, insider=1.4), False),
             ("نكتة داخلية مع سداد السياق", dict(GOOD, insider=1.4), True),
             ("محتوى عام بنفس الجودة", GOOD, True))
    for label, prof, repay in cases:
        world, react, rng = make_world(7, repay_context=repay)
        a = author_in(world, "tech", rng)
        rings, reasons = [], Counter()
        for i in range(100):
            if i % 5 == 0:
                world.new_day()
            world.passport(a, "tech").budget = 1e9
            post = world.new_post(a, "tech", prof)
            world.distribute(post, react)
            rings.append(post.ring)
            reasons[post.stop_reason] += 1
        rows[label] = (avg(rings), reasons.most_common(1)[0][0])
    lines = [f"{k}: متوسط آخر حلقة {v[0]:.2f} (سبب التوقف الأغلب: {v[1]})" for k, v in rows.items()]
    a, b, c = (rows[label][0] for label, _, _ in cases)
    insider_reason = rows[cases[0][0]][1]
    # السداد لا يضر أبدًا، ويفيد فقط حين يظهر الالتباس في الحلقات الوسطى
    ok = c > b and c > a and b >= a - 0.1 and insider_reason == "context"
    return "دَين السياق: المحتوى الداخلي لا يُرمى للغرباء", lines, ok


def s08_home_key():
    world, react, rng = make_world(8)
    a = author_in(world, "tech", rng)
    world.followers[a] = set(rng.sample(range(len(world.users)), 2000)) - {a}
    noise = random.Random(80 + OFFSET)

    def negatives(rate):
        return sum(noise.random() < rate for _ in range(m.HOME_SAMPLE))

    for _ in range(30):
        world.home_key(world.new_post(a, "tech", GOOD), negatives(0.01))
    threshold = world.home_threshold(a)
    false_alarms = sum(negatives(0.05) / m.HOME_SAMPLE > threshold for _ in range(2000)) / 2000
    world.new_day()
    debate = world.new_post(a, "tech", GOOD)
    debate_locked = world.home_key(debate, 3)        # منشور جدلي: 6% رفض
    scam1 = world.new_post(a, "tech", SPAM)
    locked1 = world.home_key(scam1, 12)              # الحساب مخترق: 24% رفض
    world.distribute(scam1, react)
    scam2 = world.new_post(a, "tech", SPAM)
    locked2 = world.home_key(scam2, 13)
    lines = [f"عتبة القفل لهذا الحساب: {threshold:.0%} رفض من أول 50 متابعًا",
             f"منشور جدلي (6%): {'مقفل' if debate_locked else 'يمر'}؛ "
             f"احتمال الإنذار الكاذب لمنشور جدلي بنسبة 5%: {false_alarms:.1%} (توقف مؤقت فقط)",
             f"منشور احتيال من حساب مخترق (24%): {'مقفل' if locked1 else 'يمر'}، "
             f"وصل لغرباء: {scam1.stranger_views}",
             f"قفلان في يوم واحد → تحقق أمني من الحساب: {'نعم' if a in world.security_check else 'لا'}"]
    ok = (not debate_locked) and locked1 and locked2 and scam1.stranger_views == 0 and a in world.security_check
    return "مفتاح البيت: المتابعون يكشفون الحساب المخترق", lines, ok


def s09_edit():
    world, react, rng = make_world(9)
    a = author_in(world, "tech", rng)
    post = world.new_post(a, "tech", GOOD)
    world.distribute(post, react)
    ring_before, views_before = post.ring, post.stranger_views
    minor = world.edit(post, react, semantic_change=0.03)
    ring_minor = post.ring
    world.passport(a, "tech").budget = 100   # رصيد كافٍ لنرى حكم الهيئة لا نفاد الرصيد
    reset = world.edit(post, react, new_profile=SPAM, semantic_change=0.9, link_changed=True)
    after = post.stranger_views - views_before
    lines = [f"منشور جيد وصل الحلقة {ring_before} ({views_before} غريبًا)",
             f"تعديل إملائي: {'لا يغير شيئًا' if not minor and ring_minor == ring_before else 'غيّر الحالة'}",
             f"تبديل المحتوى والرابط بعد الانتشار: عاد للحلقة {post.ring}، "
             f"ورفضته هيئة جديدة بعد {after} غريبًا فقط (سبب التوقف: {post.stop_reason})"]
    ok = (not minor and ring_minor == ring_before and reset and post.ring == -1
          and post.stop_reason == "jury" and after <= m.RING_BASE)
    return "الطُعم والتبديل: التعديل الجوهري يعيد المحاكمة", lines, ok


def s10_delete():
    world, react, rng = make_world(10)
    a = author_in(world, "tech", rng)
    post = world.new_post(a, "tech", SPAM)
    world.distribute(post, react)
    pp = world.passport(a, "tech")
    before = (round(pp.budget, 9), round(pp.quality(), 9))
    world.delete(post)
    world.distribute(post, react)
    after = (round(pp.budget, 9), round(pp.quality(), 9))
    lines = [f"رصيد وجودة السبام قبل الحذف: {before[0]:.1f} / {before[1]:+.2f}",
             f"بعد الحذف ومحاولة إعادة النشر: {after[0]:.1f} / {after[1]:+.2f}"]
    return "الحذف لا يمحو السجل", lines, before == after and post.status == "deleted"


def s11_passport():
    world, react, rng = make_world(11)
    a = author_in(world, "sports", rng)
    publish_days(world, react, a, "sports", GOOD, days=20, per_day=3)
    sports = world.passport(a, "sports").refill()
    health = world.passport(a, "health").refill()
    newcomer = m.Passport(0.0, m.PRIOR_R).refill()
    lines = [f"تجديده اليومي في الرياضة: {sports:.0f} نقطة",
             f"تجديده في الصحة (موضوع جديد عليه): {health:.0f} نقطة، "
             f"مقابل {newcomer:.0f} لأي حساب جديد تمامًا"]
    return "جواز السفر الموضوعي: الشهرة لا تنتقل بين المواضيع", lines, \
        health < 0.6 * sports and health <= 1.15 * newcomer


def s12_rest():
    world, react, rng = make_world(12)
    a = author_in(world, "tech", rng)
    publish_days(world, react, a, "tech", GOOD, days=10, per_day=3)
    pp = world.passport(a, "tech")
    q_before = pp.quality()
    world.new_day(60)
    lines = [f"الجودة قبل إجازة 60 يومًا: {q_before:+.3f}، وبعدها: {pp.quality():+.3f}",
             f"الرصيد بعد الإجازة: {pp.budget:.0f} (السقف {m.CAP_DAYS} أيام من التجديد)"]
    ok = abs(pp.quality() - q_before) < 1e-12 and abs(pp.budget - m.CAP_DAYS * pp.refill()) < 1e-9
    return "الراحة لا تُعاقَب", lines, ok


def s13_time():
    def wall(hours):
        return 0.5 ** (hours / 6)          # تلاشٍ تقليدي بالساعات (نصف عمر 6 ساعات)
    a_wall, b_wall = wall(5), wall(5 / 60)
    a_mizan = m.freshness(active_minutes_since=0, hours_since=5)
    b_mizan = m.freshness(active_minutes_since=0, hours_since=5 / 60)
    heavy = m.freshness(active_minutes_since=90, hours_since=5)
    lines = ["متابع يفتح التطبيق 8:00 صباحًا: منشور نُشر 3:00 فجرًا ومنشور نُشر 7:55",
             f"بالساعة التقليدية: حداثة {a_wall:.2f} مقابل {b_wall:.2f} (توقيت النشر يحسم)",
             f"بالساعة الحاضرة: {a_mizan:.2f} مقابل {b_mizan:.2f} (لا ميزة للتوقيت)",
             f"مستخدم قضى 90 دقيقة في التطبيق منذ النشر: {heavy:.2f} (رآه غالبًا، فيتراجع)"]
    ok = abs(a_mizan - b_mizan) < 0.06 and a_wall < 0.6 and heavy < 0.3
    return "الساعة الحاضرة: لا أفضل وقت للنشر", lines, ok


def s14_trends():
    rng = random.Random(14 + OFFSET)
    real_clusters = rng.sample(range(120), 25)
    real = [dict(cluster=rng.choice(real_clusters), exposed=rng.random() < 0.3,
                 derived=rng.random() < 0.2, template_sim=rng.uniform(0, 0.5), author_age=300)
            for _ in range(300)]
    camp_clusters = rng.sample(range(120), 3)
    campaign = [dict(cluster=rng.choice(camp_clusters), exposed=False, derived=False,
                     template_sim=0.92 if rng.random() < 0.85 else rng.uniform(0.3, 0.6), author_age=200)
                for _ in range(2000)]
    fresh_bots = [dict(cluster=rng.randrange(120), exposed=False, derived=False,
                       template_sim=rng.uniform(0, 0.5), author_age=rng.randint(0, 13))
                  for _ in range(3000)]
    r, c, b = m.trend_score(real), m.trend_score(campaign), m.trend_score(fresh_bots)
    lines = [f"حدث حقيقي: {len(real)} منشور، منابع مستقلة في {r} مجتمعًا",
             f"حملة منسقة: {len(campaign)} منشور، منابع مستقلة في {c} مجتمعات",
             f"حملة بحسابات جديدة موزعة: {len(fresh_bots)} منشور، منابع مستقلة في {b} مجتمعًا"]
    return "المنابع المستقلة: الحدث الحقيقي يغلب الحملة", lines, r >= 20 and c <= 3 and b == 0


def s15_pileon():
    world, react, rng = make_world(15)
    victim = author_in(world, "art", rng)
    bully = author_in(world, "art", rng, exclude={victim})
    original = world.new_post(victim, "art", AVERAGE)
    world.distribute(original, react)
    vpp = world.passport(victim, "art")
    bpp = world.passport(bully, "art")
    v_before, b_before = (vpp.budget, vpp.quality()), bpp.budget
    quote = world.quote(bully, original, dict(strong=0.10, weak=0.15, harm=0.12), react)
    vc = world.users[victim].cluster
    order = sorted(world.vec, key=lambda c: world.dist[vc][c])
    near, far = order[1:6], order[-4:]
    replies = [dict(cluster=rng.choice(near), value=rng.uniform(0.2, 0.9), minute=rng.randint(0, 300))
               for _ in range(20)]
    replies += [dict(cluster=rng.choice(far), value=rng.uniform(0.3, 1.0), minute=rng.randint(301, 360))
                for _ in range(900)]
    shown, wave, collapsed = m.rank_replies(vc, replies, world.dist, baseline_per_hour=10)
    far_shown = sum(1 for r in shown if r["cluster"] in far)
    for uid in rng.sample(range(len(world.users)), 300):
        world.report(uid, original)
    v_after = (vpp.budget, vpp.quality())
    lines = [f"الاقتباس الساخر كلّف المقتبِس {b_before - bpp.budget:+.1f} نقطة، "
             f"ورصيد الضحية تغير بمقدار {v_after[0] - v_before[0]:+.1f}",
             f"موجة 900 رد في ساعة من 4 مجتمعات بعيدة: {'رُصدت' if wave else 'لم تُرصد'}",
             f"الردود الظاهرة: {len(shown)}، منها من الموجة: {far_shown}، "
             f"والمطوية: {sum(collapsed.values())}"]
    ok = v_before == v_after and quote.author == bully and bpp.budget != b_before and wave and far_shown <= 1
    return "الهجوم الجماعي: الضحية محمية والمُضخِّم يدفع", lines, ok


def s16_newcomers():
    world, react, rng = make_world(16)
    weekly, outsiders, used = {}, 0, set()
    for label, profile in (("وافد صادق", GOOD), ("وافد سبام", SPAM)):
        a = author_in(world, "tech", rng, used)
        used.add(a)
        world.users[a].age_days = 0
        weeks = []
        for _ in range(3):
            views = 0
            for _ in range(7):
                world.new_day()
                for _ in range(3):
                    post = world.new_post(a, "tech", profile)
                    newcomer = world.users[a].age_days < m.NEWCOMER_DAYS
                    world.distribute(post, react)
                    views += post.stranger_views
                    if newcomer:
                        outsiders += sum(1 for j in post.jurors_seen if not world.users[j].volunteer)
            weeks.append(views / 7)
        weekly[label] = weeks
    lines = [f"{k}: ظهورات الغرباء يوميًا في الأسابيع الثلاثة: " + " ← ".join(f"{w:.0f}" for w in v)
             for k, v in weekly.items()]
    lines.append(f"محلفون غير متطوعين قيّموا الوافدين في أسبوعيهم الأولين: {outsiders}")
    honest, spam = weekly["وافد صادق"], weekly["وافد سبام"]
    return "الوافدون الجدد: فرصة عادلة بلا باب للسبام", lines, \
        honest[2] > honest[0] and spam[2] <= spam[0] and outsiders == 0


def s17_retrial():
    world, react, rng = make_world(17)
    a = author_in(world, "tech", rng)
    failed = recovered = 0
    trials = 300
    for i in range(trials):
        if i % 40 == 0:
            world.new_day()
        world.passport(a, "tech").budget = 1e9
        post = world.new_post(a, "tech", BORDERLINE)
        world.distribute(post, react)
        if post.stop_reason == "jury" and post.ring == -1:
            failed += 1
            recovered += world.retrial(post, react)
    lines = [f"منشورات جيدة-حدّية سقطت في الحلقة الأولى بسوء الحظ: {failed / trials:.0%}",
             f"أنقذتها إعادة المحاكمة: {recovered / max(1, failed):.0%} منها"]
    return "إعادة المحاكمة تنقذ ضحايا الحظ", lines, failed > 0 and recovered / failed >= 0.5


def s18_correction():
    world, react, rng = make_world(18)
    misleading = dict(strong=0.22, weak=0.2, harm=0.06)
    author = author_in(world, "health", rng)
    a_cluster = world.users[author].cluster

    def spread_post(a):
        for _ in range(10):
            world.passport(a, "health").budget = 500
            p = world.new_post(a, "health", misleading)
            world.distribute(p, react)
            if p.ring >= 0:
                return p
        return p

    post = spread_post(author)
    harm_before = post.harm_charged
    fixer = rng.choice([u.uid for u in world.users.values()
                        if u.cluster != a_cluster and world.vec[u.cluster]["health"] >= 0.05])
    refund, credit = world.accept_correction(post, fixer)
    colluder = rng.choice([u for u in world.by_cluster[a_cluster] if u != author])
    post2 = spread_post(author)
    refund2, credit2 = world.accept_correction(post2, colluder)
    tried = 0
    while "health" not in world.users[fixer].witness and tried < 15:
        tried += 1
        other = author_in(world, "health", rng, exclude={author, fixer})
        if world.users[other].cluster != world.users[fixer].cluster:
            world.accept_correction(spread_post(other), fixer)
    lines = [f"منشور مضلل تحمّل خصم ضرر {harm_before:.1f}، وقبِل صاحبه تصحيحًا مستقلًا: "
             f"استرد {refund:.1f} (مكافأة التواضع)، والمصحّح كسب {credit:.1f}",
             f"تصحيح من صديق في نفس المجتمع: استرداد {refund2:.1f} ومكافأة {credit2:.1f}",
             f"المصحّح صار شاهد خبرة في الصحة بعد تصحيح 3 كتّاب: "
             f"{'نعم' if 'health' in world.users[fixer].witness else 'لا'}"]
    ok = (harm_before > 0 and abs(refund - 0.5 * harm_before) < 1e-9 and credit > 0
          and refund2 == credit2 == 0 and "health" in world.users[fixer].witness)
    return "التصحيح والتواضع وشهود الخبرة", lines, ok


SCENARIOS = [s01_quality, s02_twin, s03_pod, s04_brigade, s05_bots, s06_mirror, s07_context,
             s08_home_key, s09_edit, s10_delete, s11_passport, s12_rest, s13_time, s14_trends,
             s15_pileon, s16_newcomers, s17_retrial, s18_correction]


def main():
    global OFFSET
    OFFSET = int(sys.argv[1]) if len(sys.argv) > 1 else 0
    passed = 0
    for i, scenario in enumerate(SCENARIOS, 1):
        title, lines, ok = scenario()
        passed += bool(ok)
        print(f"{'✓' if ok else '✗'} {i:02d}. {title}")
        for line in lines:
            print(f"      {line}")
    print(f"\nالنتيجة: {passed}/{len(SCENARIOS)} سيناريو نجح")
    return 0 if passed == len(SCENARIOS) else 1


if __name__ == "__main__":
    sys.exit(main())
