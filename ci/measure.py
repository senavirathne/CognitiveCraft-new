import statistics
def sample(ticks):
    values=sorted(ticks[200:])
    if len(values)<100:raise ValueError('insufficient ticks')
    return dict(mean=statistics.mean(values),p99=values[(99*len(values)-1)//100],maximum=max(values))
