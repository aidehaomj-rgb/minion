from billing import calc_total


def render(items):
    return "合计: " + str(calc_total(items))
