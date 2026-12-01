"""
خوارزمية «استرداد الوصول» (Reach Refund) - نموذج توضيحي مستقل.

الفكرة:
  الوصول إلى غرباء له ثمن. المنشور الجيد يسترد ثمنه من تفاعل الغرباء،
  والمنشور الرديء يدفع ثمنه من رصيد صاحبه، فيتوقف توسعه وحده.

التشغيل:
  python3 reach_refund_idea.py
"""

import random

RING_SIZES = [10, 30, 90, 270]  # حجم كل حلقة من الغرباء؛ الحلقة الأولى تجربة صغيرة
THRESHOLD = 0.15                # الحد الأدنى للقيمة الصافية كي يتوسع المنشور
NEG_PENALTY = 2                 # خصم إضافي لكل تفاعل سلبي (كتم أو إبلاغ)
DAILY_CAP = 300                 # أقصى رصيد يمكن ادخاره
POSTS_PER_DAY = 5
DAYS = 30


class Account:
    def __init__(self, name, p_pos, p_neg):
        self.name = name
        self.p_pos = p_pos          # احتمال تفاعل إيجابي من غريب (يمثل جودة المحتوى)
        self.p_neg = p_neg          # احتمال تفاعل سلبي من غريب
        self.pos_total = 0          # مجموع التفاعلات الإيجابية من الغرباء
        self.neg_total = 0          # مجموع التفاعلات السلبية من الغرباء
        self.budget = 0             # رصيد الوصول الحالي
        self.stranger_views = 0     # عدد ظهورات منشوراته أمام الغرباء

    def quality(self):
        # تقدير بسيط بتصحيح لابلاس: الحساب الجديد يبدأ عند 0.5
        return (self.pos_total + 1) / (self.pos_total + self.neg_total + 2)

    def daily_refill(self):
        # التجديد اليومي بين 5 و100 نقطة حسب الجودة التاريخية
        return round(5 + 95 * self.quality())

    def new_day(self):
        self.budget = min(self.budget + self.daily_refill(), DAILY_CAP)

    def publish(self):
        for size in RING_SIZES:
            if self.budget < size:  # الرصيد لا يكفي لعرض هذه الحلقة
                break

            pos = neg = 0
            for _ in range(size):
                r = random.random()
                if r < self.p_neg:
                    neg += 1
                elif r < self.p_neg + self.p_pos:
                    pos += 1

            # تكلفة الظهور: محايد = 1، إيجابي = 0 (مُسترد)، سلبي = 3
            self.budget -= size - pos + NEG_PENALTY * neg
            self.pos_total += pos
            self.neg_total += neg
            self.stranger_views += size

            # التوسع للحلقة التالية يتطلب قيمة صافية كافية
            if (pos - NEG_PENALTY * neg) / size < THRESHOLD:
                break


def main():
    random.seed(7)
    accounts = [
        Account("محتوى ممتاز", p_pos=0.35, p_neg=0.02),
        Account("محتوى عادي", p_pos=0.12, p_neg=0.05),
        Account("سبام", p_pos=0.03, p_neg=0.30),
    ]
    weekly = {acc.name: [] for acc in accounts}

    for _ in range(DAYS):
        for acc in accounts:
            before = acc.stranger_views
            acc.new_day()
            for _ in range(POSTS_PER_DAY):
                acc.publish()
            weekly[acc.name].append(acc.stranger_views - before)

    print(f"{'الحساب':<14}{'أول 7 أيام':>12}{'آخر 7 أيام':>12}{'الجودة':>8}{'الرصيد':>8}")
    for acc in accounts:
        days = weekly[acc.name]
        first = sum(days[:7]) / 7
        last = sum(days[-7:]) / 7
        print(f"{acc.name:<14}{first:>12.1f}{last:>12.1f}{acc.quality():>8.2f}{acc.budget:>8}")
    print("\n(الأرقام = متوسط ظهورات أمام غرباء في اليوم)")


if __name__ == "__main__":
    main()
