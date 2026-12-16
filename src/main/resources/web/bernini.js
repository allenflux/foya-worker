'use strict';

// The service returns a chronological list of complete hours in Beijing time.
// Keep those wall-clock labels even if the browser is in another time zone.
(() => {
  const t = appText;
  const HOUR = 3600000;
  const week = 168;
  const date = time => time.slice(5,10).replace('-', '/');
  const time = iso => iso.slice(11,16);
  const pad = n => String(n).padStart(2,'0');
  const amount = n => n.toLocaleString('en-US');
  const average = n => n.toLocaleString('en-US',{minimumFractionDigits:1,maximumFractionDigits:1});
  const sum = rows => rows.reduce((total,row) => total + row.count, 0);
  const label = row => date(row.startTime) + ' ' + time(row.startTime);
  const interval = row => label(row) + '–' + pad(Number(row.startTime.slice(11,13))+1) + ':00';
  const active = () => location.hash === '#bernini';
  const chart = $('#bn-chart');
  let report, progress, failure, request, nextUpdate, renderFrame;
  let range = week, compareMode = 'day', detailMode = 'count';
  let sample, sampling;
  let plotting, printing = false;

  function validate(data) {
    const start = Date.parse(data.startTime);
    const count = n => Number.isSafeInteger(n) && n>=0;
    const valid = (d,n) => d?.count===n && count(n) && count(d.over30mCount) && d.over30mCount<=n &&
      [d.avgSeconds,d.p50Seconds,d.p95Seconds].every(v=>n ? Number.isFinite(v) && v>=0 : v===null);
    if (data.workflowName !== $('.bn-workflow').textContent || data.timezone !== 'Asia/Shanghai' ||
        !Array.isArray(data.hours) || data.hours.length !== week ||
        Date.parse(data.endTime) !== start + week * HOUR || !Number.isFinite(Date.parse(data.queriedAt)) ||
        data.hours.some((row,i) => Date.parse(row.startTime) !== start + i * HOUR ||
            !count(row.createdCount) || !count(row.failedCount) || row.failedCount>row.createdCount ||
            !valid(row.duration,row.count)) || sum(data.hours) !== data.total || !valid(data.week,data.total) ||
        !Array.isArray(data.days) || data.days.some(day => !valid(day.duration,sum(data.hours.filter(r=>r.startTime.startsWith(day.date))))) ||
        !valid(data.last24,sum(data.hours.slice(-24))) || !valid(data.previous24,sum(data.hours.slice(-48,-24))) ||
        !valid(data.today,data.days.at(-1)?.duration.count) || !valid(data.yesterdaySameHours,data.yesterdaySameHours?.count)) {
      throw new Error(t('小时数据不完整，请重新查询。','Incomplete hourly data. Please refresh.'));
    }
  }

  function change(value, base) {
    if (!base) return t('前期为 0','Previous period 0');
    if (value === base) return t('持平','Unchanged');
    const percentage = Math.abs(value - base) / base * 100;
    const direction = value > base ? t('上升 ','+') : t('下降 ','−');
    return direction + (percentage < 0.05 ? '&lt;0.1' : percentage.toFixed(1)) + '%';
  }

  function comparison(value, base, title) {
    const color = !base || value === base ? '' : value < base ? 'bn-down' : 'bn-up';
    return title + ' <b class="' + color + '">' + change(value,base) + '</b>';
  }

  function renderSummary() {
    const {hours,total,startTime,endTime,queriedAt,lookbackHours,updatedAtCount,invalidTimeCount} = report;
    const last = hours.at(-1);
    const latest = sum(hours.slice(-24)), preceding = sum(hours.slice(-48,-24));
    const metric = (title,value,detail) =>
      '<div><span>' + title + '</span><strong>' + value + '</strong><div>' + detail + '</div></div>';
    $('#bn-period').textContent = startTime.slice(0,16).replace('T',' ') + ' – ' +
      endTime.slice(0,16).replace('T',' ') + t('  ·  北京时间（UTC+8）','  ·  Beijing time (UTC+8)');
    $('#bn-freshness').textContent = t('数据更新于 ','Updated ') + date(queriedAt) + ' ' + time(queriedAt) +
      t('  ·  每小时自动更新','  ·  Hourly refresh');
    $('#bn-metrics').innerHTML = [
      metric(t('上一完整小时','Last full hour'),amount(last.count),interval(last)),
      metric(t('近 24 小时完成','Last 24 hours'),amount(latest),
        comparison(latest,preceding,t('较前 24 小时','vs prior 24h'))),
      metric(t('近 24 小时平均耗时（分）','Mean time · 24h (min)'),minutes(report.last24.avgSeconds),
        t('前 24 小时 ','Prior 24h ') + minutes(report.previous24.avgSeconds) + t(' 分钟',' min')),
      metric(t('近 7 天完成','Last 7 days'),amount(total),
        t('每小时平均 ','Hourly average ') + average(total / week))
    ].join('');

    // Only compare like-for-like hours. At midnight, use the entire day just closed.
    const n = Number(endTime.slice(11,13)) || 24;
    const day = sum(hours.slice(-n)), prior = sum(hours.slice(-n-24,-24));
    const period = date(last.startTime) + ' 00:00–' + pad(n) + ':00';
    $('#bn-insight').innerHTML = t(
      '<strong>' + period + '</strong> 共完成 <strong>' + amount(day) + '</strong> 单，平均每小时 ' +
      average(day/n) + ' 单，' + comparison(day,prior,'较前一天同期（' + amount(prior) + ' 单）') + '。',
      '<strong>' + period + '</strong> · <strong>' + amount(day) + '</strong> completions, ' +
      average(day/n) + ' per hour. ' + comparison(day,prior,'Change vs ' + amount(prior) + ' over the same hours a day earlier') + '.');
    const approx = updatedAtCount ? t(
      amount(updatedAtCount) + ' 单以最后更新时间近似完成时间。',
      amount(updatedAtCount) + ' completion times are estimated from the last update. ') : '';
    $('#bn-series-name').textContent = updatedAtCount ? t('估算完成量（单）','Estimated completions') : t('完成量（单）','Completions');
    $('#bn-excluded').hidden = !invalidTimeCount;
    if (invalidTimeCount) $('#bn-excluded').textContent = t(
      '另有 ' + amount(invalidTimeCount) + ' 单的完成或更新时间早于创建时间，未计入完成量和耗时。',
      amount(invalidTimeCount) + ' tasks were excluded from completions and elapsed time because their completion or update preceded creation.');
    $('#bn-method').textContent = t(
      'P0 全渠道任务按工作流原名匹配并去重，完成量和耗时仅统计成功任务（status=2）。' + approx +
      '额外回查窗口前 ' + lookbackHours + ' 小时创建的任务，更早创建的长任务可能遗漏。',
      'All P0 channels, exact workflow match, deduplicated. Completions and elapsed time cover successful tasks only. ' +
      approx + 'The last 168 complete hours include tasks created up to ' + lookbackHours + ' hours before the window. Older tasks may be missed.');
  }

  const minutes = s => s == null ? '—' : average(s/60);
  const percentage = (n,d) => d ? average(100*n/d) + '%' : '—';
  const totalOf = (rows,key) => rows.reduce((n,row) => n+row[key],0);

  function cohorts() {
    const day = compareMode === 'day';
    const n = day ? Number(report.endTime.slice(11,13)) || 24 : 24;
    return (day ? ['today','yesterdaySameHours'] : ['last24','previous24']).map((key,i) => {
      const offset = week-i*24;
      const hours = report.hours.slice(offset-n,offset);
      const period = day ? date(hours[0].startTime) + ' 00–' + pad(n) + t(' 时','h')
        : i === 0 ? t('近 24 小时','Last 24h') : t('前 24 小时','Prior 24h');
      return {period,key,duration:report[key],created:totalOf(hours,'createdCount'),failed:totalOf(hours,'failedCount')};
    });
  }

  function renderComparison() {
    const periods = cohorts();
    const fields = [
      [t('新建量','Created'), p => amount(p.created)],
      [t('新建中失败','Failed / new'), p => percentage(p.failed,p.created)],
      [t('完成量','Completed'), p => amount(p.duration.count)],
      [t('平均耗时','Average'), p => minutes(p.duration.avgSeconds)],
      [t('中位数','Median'), p => minutes(p.duration.p50Seconds)],
      [t('P95 耗时','P95'), p => minutes(p.duration.p95Seconds)],
      [t('超 30 分钟','Over 30 min'), p => percentage(p.duration.over30mCount,p.duration.count)]
    ];
    $('#bn-comparison').innerHTML = '<div><span>' + t('时段','Period') + '</span>' +
      fields.map(([label]) => '<span>'+label+'</span>').join('') + '</div>' +
      periods.map(p => '<div><strong>'+p.period+'</strong>' + fields.map(([,fmt],i) =>
        '<span>' + fmt(p) + (i>=3 && i<=5 && p.duration.count ? '<small>' + t(' 分',' min') + '</small>' : '') + '</span>').join('') + '</div>').join('');
    renderSample();
  }

  function renderSample() {
    const box = $('#bn-sample');
    const title = '<h3>' + t('调度抽样 · 单均耗时拆分','Scheduler sample · Mean time breakdown') + '</h3>';
    if (!sample || sample.pending || sample.error) {
      const hint = sample?.error ? t('调度记录暂不可用，全量耗时仍可查看。','Scheduler unavailable. Full elapsed times are shown above.') :
        t('正在匹配调度记录…','Matching scheduler records…') + (sample?.total ? ' '+sample.completed+'/'+sample.total : '');
      box.innerHTML = title + '<span class="bn-caption">'+hint+'</span>';
      return;
    }
    const items = cohorts().map(({period,key}) => ({period, ...sample[key]}));
    const head = [t('时段','Period'),t('匹配 / 抽取','Matched / drawn'),t('调度前','Pre-schedule'),t('调度中','Scheduling'),t('执行前合计','Before run'),t('实际执行','Execution'),
      t('执行后','After run'),t('有重试','Retried'),t('视频片长','Video length')];
    const min = s => s == null ? '—' : minutes(s) + t(' 分',' min');
    const sec = s => s == null ? "—" : average(s)+t(" 秒"," s");
    const rows = items.map(s => [s.period, s.count+' / '+s.requested,
      min(s.avgPreScheduleSeconds),sec(s.avgSchedulingSeconds),min(s.avgBeforeSeconds),min(s.avgExecutionSeconds),sec(s.avgAfterSeconds),
      s.retryKnownCount ? s.retryCount+' / '+s.retryKnownCount : '—',
      s.videoCount ? average(s.avgVideoSeconds)+t(' 秒',' s') : '—']);
    const counts = items.map(s => [s.scheduleCount,s.phaseCount,s.videoCount].join(' / '));
    const delta = key => {
      const diff = Math.round(items[0][key]-items[1][key]);
      const seconds = Math.abs(diff);
      const mins = Math.floor(seconds/60);
      return (diff>0 ? '+' : diff<0 ? '−' : '') +
        (mins ? mins+t(' 分 ','m ') : '') + seconds%60+t(' 秒','s');
    };
    const comparison = items.every(s => s.scheduleCount>=3 && s.phaseCount>=3 &&
      Number.isFinite(s.avgPreScheduleSeconds) && Number.isFinite(s.avgExecutionSeconds)) ?
      '<div class="bn-sample-change">'+t('样本较上期　调度前 ','Sample vs prior period　Pre-schedule ') +
      '<b>'+delta('avgPreScheduleSeconds')+'</b>'+t('　·　实际执行 ','　·　Execution ')+'<b>'+delta('avgExecutionSeconds')+'</b></div>' : '';
    box.innerHTML = '<div class="bn-sample-head">'+title+comparison+'</div><div class="bn-scroll"><table><thead><tr>' +
      head.map(h => '<th scope="col">'+h+'</th>').join('') + '</tr></thead><tbody>' +
      rows.map(([name,...cells]) => '<tr><th scope="row">'+name+'</th>'+cells.map(c => '<td>'+c+'</td>').join('')+'</tr>').join('') +
      '</tbody></table></div><p class="bn-caption">' +
      t('每小时最多抽 3 单，按最后一次成功执行拆分。执行前合计包含调度前等待、可能的重试、调度及启动时间。抽样均值与全量均值可能不同。',
        'Up to 3 tasks per hour. Before-run time includes scheduling, waiting and possible retries. Execution covers the final successful run. After-run time includes delivery. Samples may differ from all completions.') +
      '<br>' + t('有效样本数（调度 / 执行前后 / 片长）　','Valid timings (scheduler / phases / video)　') + items.map((s,i) => s.period + ' · ' + counts[i]).join('　') + '</p>';
  }

  async function loadSample(endTime) {
    if (sample?.endTime === endTime && !sample.error && !sample.pending) return;
    if (sampling?.endTime === endTime) return;
    sampling?.controller.abort();
    const job = {endTime,controller:new AbortController()};
    sampling = job;
    sample = null;
    renderSample();
    try {
      const stop = performance.now()+105000;
      do {
        const data = await api('/api/bernini/execution?endTime='+encodeURIComponent(endTime),{signal:job.controller.signal});
        if (job !== sampling) return;
        if (!data.pending && data.endTime !== endTime) throw new Error('Window changed');
        sample = data;
        renderSample();
        if (!data.pending) return;
        await new Promise(resolve => setTimeout(resolve,400));
      } while (performance.now()<stop);
      throw new Error('Timed out');
    } catch {
      if (job === sampling) {
        sample = {error:true};
        renderSample();
      }
    } finally {
      if (job === sampling) sampling = null;
    }
  }

  function renderDaily() {
    const head = [t('日期','Date'),t('新建','Created'),t('当前失败','Failed now'),t('完成','Completed'),
      t('平均 / 分','Mean (min)'),t('中位 / 分','Median (min)'),t('P95 / 分','P95 (min)'),t('超 30 分钟','Over 30 min')];
    const rows = report.days.map(({date:day,duration:d}) => {
      const hours = report.hours.filter(row => row.startTime.startsWith(day));
      const incoming = totalOf(hours,'createdCount'), failed = totalOf(hours,'failedCount');
      const cells = [amount(incoming),amount(failed)+' · '+percentage(failed,incoming),amount(d.count),minutes(d.avgSeconds),
        minutes(d.p50Seconds),minutes(d.p95Seconds),amount(d.over30mCount)+' · '+percentage(d.over30mCount,d.count)];
      return '<tr><th scope="row">'+date(day)+' <small>'+hours.length+'h</small></th>' +
        cells.map(c => '<td>'+c+'</td>').join('') + '</tr>';
    });
    $('#bn-daily').innerHTML = '<thead><tr>' + head.map(h => '<th scope="col">'+h+'</th>').join('') +
      '</tr></thead><tbody>'+rows.join('')+'</tbody>';
    $('#bn-week').textContent = t('全周均值 ','Week mean ') + minutes(report.week.avgSeconds) +
      t(' 分钟　·　P95 ',' min  ·  P95 ') + minutes(report.week.p95Seconds) + t(' 分钟',' min');
  }

  function renderTable() {
    const byVolume = detailMode === 'count';
    const value = row => byVolume ? row.count : row.duration[detailMode];
    const peak = Math.max(...report.hours.map(value));
    const columns = Array.from({length:24},(_,i) => i);
    const heading = [t('日期','Date'),t('合计','Total'),byVolume ? t('时均','Avg/h') :
      detailMode==='avgSeconds' ? t('均值','Mean') : 'P95',...columns.map(pad)];
    const rows = report.days.map(({date:day,duration}) => {
      const data = report.hours.filter(row => row.startTime.startsWith(day));
      const entries = new Map(data.map(row => [Number(row.startTime.slice(11,13)),row]));
      const cells = columns.map(i => {
        const row = entries.get(i);
        if (!row || value(row)==null) return '<td class="bn-out">–</td>';
        const level = peak ? Math.round(value(row)/peak*6) : 0;
        const display = byVolume ? amount(row.count) : minutes(value(row));
        const title = interval(row) + ' · ' + amount(row.count) + t(' 单 · 均值 ',' tasks · mean ') +
          minutes(row.duration.avgSeconds) + ' · P95 ' + minutes(row.duration.p95Seconds) + t(' 分钟',' min');
        return '<td class="bn-level-' + level + '" title="' + title + '">' + display + '</td>';
      });
      return '<tr><th scope="row">' + date(day) + '<small>' + data.length + 'h</small></th><td>' +
        amount(duration.count) + '</td><td>' + (byVolume ? average(duration.count/data.length) : minutes(duration[detailMode])) +
        '</td>' + cells.join('') + '</tr>';
    });
    $('#bn-table').innerHTML = '<thead><tr>' + heading.map(h => '<th scope="col">' + h + '</th>').join('') +
      '</tr></thead><tbody>' + rows.join('') + '</tbody>';
    $('#bn-scale').innerHTML = '0 ' + Array.from({length:7},(_,i) => '<i class="bn-level-' + i + '"></i>').join('') +
      ' ' + (byVolume ? amount(peak) + t(' 单',' tasks') : minutes(peak) + t(' 分钟',' min'));
  }

  // Plot counts and durations on a shared clock, each with its own zero-based scale.
  function renderChart() {
    if (!report || !active() || !chart.clientWidth) return;
    const span = printing ? week : range;
    const rows = report.hours.slice(-span);
    const values = rows.map(row => row.count);
    const means = rows.map((_,i) => {
      const end = week - span + i + 1;
      return end < 6 ? null : sum(report.hours.slice(end-6,end)) / 6;
    });
    const metric = field => rows.map(r => r.count ? r.duration[field]/60 : null);
    const avg = metric('avgSeconds'), p95 = metric('p95Seconds');
    const width = printing ? 1220 : chart.clientWidth, height = printing ? 294 : chart.clientHeight;
    const mobile = width < 615;
    const peak = Math.max(...values), low = Math.min(...values);
    const scale = points => {
      const max = Math.max(1,...points);
      const base = Math.pow(10,Math.floor(Math.log10(max / 4)));
      const step = Math.max(1,[1,1.5,2,2.5,3,4,5,6,8,10].map(n => n * base).find(n => n >= max / 4));
      return {step,top:Math.ceil(max / step) * step};
    };
    const volume = scale([...values,...means]), duration = scale([...avg,...p95]);
    const left = 14 + Math.max(amount(volume.top).length,amount(duration.top).length)*7, right = width-16;
    const baseline = height - 29, middle = Math.floor((baseline-40)/2);
    const x = i => left + i * (right-left) / (rows.length-1);
    const y = n => middle - n / volume.top * (middle-12);
    const z = n => baseline - n / duration.top * (baseline-middle-50);
    const path = (points,axis) => points.map((n,i) => n == null ? '' :
      ((i===0 || points[i-1]==null) ? 'M' : 'L') + x(i).toFixed(2) + ',' + axis(n).toFixed(2)).join('');
    const parts = [
      '<svg class="bn-plot" aria-hidden="true" viewBox="0 0 ' + width + ' ' + height + '">',
      '<defs><linearGradient id="bn-fill" x1="0" y1="0" x2="0" y2="1"><stop stop-color="#3b82f6" stop-opacity=".19"/><stop offset="1" stop-color="#3b82f6" stop-opacity=".015"/></linearGradient></defs>'
    ];
    for (const [axis,{top,step}] of [[y,volume],[z,duration]]) {
      for (let n=0; n<=top; n+=step) {
        parts.push(`<path class="bn-grid" d="M${left} ${axis(n)}H${right}"/><text x="${left-10}" y="${axis(n)+4}" text-anchor="end">${amount(n)}</text>`);
      }
    }
    const every = span === week ? 24 : span === 72 ? (mobile ? 24 : 12) : (mobile ? 6 : 3);
    let lastTick = -Infinity;
    rows.forEach((row,i) => {
      if (Number(row.startTime.slice(11,13)) % every !== 0 || x(i)-lastTick < (span === 72 ? 72 : 52)) return;
      lastTick = x(i);
      const caption = span === week ? date(row.startTime) : span === 24 ? time(row.startTime) :
        date(row.startTime) + ' ' + row.startTime.slice(11,13) + t('时','h');
      const tick = Math.min(x(i),width - (span === 72 ? 34 : 16));
      parts.push(`<path class="bn-vertical" d="M${x(i)} 12V${middle}M${x(i)} ${middle+50}V${baseline}"/><text x="${tick}" y="${height-6}" text-anchor="middle">${caption}</text>`);
    });
    const line = path(values,y);
    parts.push(`<path fill="url(#bn-fill)" d="${line}L${right},${middle}H${left}Z"/>
      <path class="bn-line" d="${line}"/><path class="bn-mean" d="${path(means,y)}"/>
      <circle class="bn-last" cx="${right}" cy="${y(values.at(-1))}" r="4.5"/>
      <g transform="translate(0 ${middle+25})">
        <path class="bn-avg" d="M1 0h19"/><text x="26" y="4">${t('平均总耗时（分）','Mean (min)')}</text>
        <path class="bn-p95" d="M137 0h19"/><text x="162" y="4">${t('P95 耗时（分）','P95 (min)')}</text>
      </g>
      <path class="bn-avg" d="${path(avg,z)}"/><path class="bn-p95" d="${path(p95,z)}"/>
      <g id="bn-marker" visibility="hidden"><path d="M0 12V${baseline}"/><circle r="5"/><circle class="bn-time-dot" r="5"/></g>
      </svg><div id="bn-tooltip" hidden></div>`);
    // A lone hour between two empty buckets has no line segment.
    for (const [series,color] of [[avg,'#7752b8'],[p95,'#b65714']]) {
      series.forEach((value,i) => {
        if (value != null && series[i-1] == null && series[i+1] == null) {
          parts.splice(-1,0,`<circle cx="${x(i)}" cy="${z(value)}" r="3" fill="${color}"/>`);
        }
      });
    }
    chart.innerHTML = parts.join('');
    plotting = {rows,means,x,y,z,left,right,index:rows.length-1};
    chart.setAttribute('aria-valuemax',span);
    chart.setAttribute('aria-valuenow',span);
    chart.setAttribute('aria-valuetext',interval(rows.at(-1)) + ' · ' + values.at(-1));
    const extreme = value => amount(value) + (mobile || peak === low ? '' : ' (' + label(rows[values.indexOf(value)]) + ')');
    $('#bn-extremes').textContent = t('最高 ','High ') + extreme(peak) + '  ·  ' + t('最低 ','Low ') + extreme(low);
    if (document.activeElement === chart) inspect(rows.length - 1);
  }

  function inspect(index) {
    if (!plotting) return;
    const {rows,x,y,z,means} = plotting;
    const i = Math.max(0,Math.min(rows.length - 1,index));
    plotting.index = i;
    const row = rows[i];
    const marker = $('#bn-marker'), tooltip = $('#bn-tooltip');
    marker.setAttribute('transform','translate(' + x(i) + ' 0)');
    marker.querySelector('circle').setAttribute('cy',y(row.count));
    const dot = marker.querySelector('.bn-time-dot');
    dot.setAttribute('visibility',row.count ? 'visible' : 'hidden');
    dot.setAttribute('cy',z(row.duration.avgSeconds/60));
    marker.setAttribute('visibility','visible');
    tooltip.innerHTML = '<div>' + interval(row) + '</div><strong>' + amount(row.count) + t(' 单',' tasks') + '</strong>' +
      (means[i] == null ? '' : '<div>' + t('6 小时均值 ','6h average ') + average(means[i]) + '</div>');
    tooltip.innerHTML += '<div>'+t('新建 / 失败 ','New / failed ')+row.createdCount+' / '+row.failedCount+'</div>' +
      '<div>'+t('平均耗时 ','Mean ')+minutes(row.duration.avgSeconds)+t(' 分钟',' min')+'</div>' +
      '<div>P50 / P95　'+minutes(row.duration.p50Seconds)+' / '+minutes(row.duration.p95Seconds)+t(' 分钟',' min')+'</div>' +
      '<div>'+t('超 30 分钟 ','Over 30 min ')+percentage(row.duration.over30mCount,row.count)+'</div>';
    tooltip.hidden = false;
    const w = tooltip.offsetWidth;
    tooltip.style.left = Math.max(0, x(i)+w+15 > chart.clientWidth ? x(i)-w-12 : x(i)+12) + 'px';
    tooltip.style.top = Math.max(0,Math.min(chart.clientHeight-tooltip.offsetHeight,y(row.count)-44)) + 'px';
    chart.setAttribute('aria-valuenow',i+1);
    chart.setAttribute('aria-valuetext',tooltip.innerText);
  }

  function hideDetails() {
    if (!plotting) return;
    $('#bn-marker').setAttribute('visibility','hidden');
    $('#bn-marker .bn-time-dot').setAttribute('visibility','hidden');
    $('#bn-tooltip').hidden = true;
  }

  function inspectPointer(event) {
    if (!plotting) return;
    const {left,right,rows} = plotting;
    const position = (event.clientX - chart.getBoundingClientRect().left - left) / (right-left);
    inspect(Math.round(position * (rows.length-1)));
  }
  chart.addEventListener('pointermove',inspectPointer);
  chart.addEventListener('pointerdown',inspectPointer);
  chart.addEventListener('pointerleave',e => { if (e.pointerType === 'mouse') hideDetails(); });
  chart.addEventListener('blur',hideDetails);
  chart.addEventListener('focus',() => { if (plotting) inspect(plotting.index); });
  chart.addEventListener('keydown',e => {
    if (!plotting) return;
    if (e.key === 'Escape') return hideDetails();
    const steps = {ArrowRight:1,ArrowLeft:-1,ArrowUp:1,ArrowDown:-1,Home:-range,End:range};
    if (!Object.hasOwn(steps,e.key)) return;
    e.preventDefault();
    inspect(plotting.index+steps[e.key]);
  });
  function selectMode(selector,apply) {
    const group = $(selector);
    group.addEventListener('click',event => {
      const target = event.target.closest('button');
      if (!target) return;
      for (const button of group.children) button.setAttribute('aria-pressed',String(button===target));
      apply(target.dataset.mode);
    });
  }
  selectMode('#bn-comparisons',mode => { compareMode=mode; renderComparison(); });
  selectMode('#bn-detail-mode',mode => { detailMode=mode; renderTable(); });
  $('#bn-ranges').addEventListener('click',event => {
    const target = event.target.closest('button');
    if (!target) return;
    range = Number(target.dataset.range);
    for (const button of $('#bn-ranges').children) button.setAttribute('aria-pressed',String(button === target));
    renderChart();
  });
  new ResizeObserver(() => {
    cancelAnimationFrame(renderFrame);
    renderFrame = requestAnimationFrame(renderChart);
  }).observe(chart);

  function download() {
    const header = t('工作流,小时起点（北京时间）,新建任务数,新建中当前失败数,成功完成数,平均总耗时（秒）,P50（秒）,P95（秒）,超过30分钟数',
      'Workflow,Hour starting (UTC+8),Created,Currently failed among created,Completed,Mean elapsed (s),P50 (s),P95 (s),Over 30 min');
    const seconds = n => n == null ? '' : n.toFixed(3);
    const lines = report.hours.map(row => [report.workflowName,row.startTime.slice(0,19).replace('T',' '),row.createdCount,
      row.failedCount,row.count,seconds(row.duration.avgSeconds),seconds(row.duration.p50Seconds),seconds(row.duration.p95Seconds),
      row.duration.over30mCount].join(','));
    const csv = new Blob(['\uFEFF',[header,...lines].join('\r\n')],{type:'text/csv;charset=utf-8'});
    const a = document.createElement('a');
    a.href = URL.createObjectURL(csv);
    a.download = 'bernini-168h-' + report.endTime.slice(0,13) + '-UTC8.csv';
    a.click();
    setTimeout(() => URL.revokeObjectURL(a.href),1000);
  }
  $('#bn-csv').addEventListener('click',download);
  $('#bn-print').addEventListener('click',() => window.print());
  window.addEventListener('beforeprint',() => { printing = true; renderChart(); });
  window.addEventListener('afterprint',() => { printing = false; renderChart(); });

  function renderNotice() {
    const notice = $('#bn-notice');
    notice.hidden = !failure && !request;
    notice.classList.toggle('bn-error',!!failure);
    $('#bn-refresh').disabled = !!request;
    $('#bn-refresh').classList.toggle('bn-loading',!!request);
    $('#bn-csv').disabled = $('#bn-print').disabled = !report;
    if (failure) {
      notice.textContent = (report ? t('更新失败，保留上次结果。','Refresh failed. Showing the last snapshot. ') :
        t('暂时无法生成报告。','Report unavailable. ')) +
        displayServerMessage(failure.message,'Please retry in a moment.');
    } else if (request) {
      const value = progress ? Math.round(progress.completedSlices * 100 / progress.totalSlices) : 0;
      notice.textContent = t('正在核对近 7 天的任务与耗时…','Checking tasks and durations for the last 7 days…') +
        (progress ? '  ' + value + '%' : '');
      const bar = document.createElement('progress');
      bar.max = 100;
      if (progress) bar.value = value;
      notice.append(bar);
    }
  }

  function render() {
    renderNotice();
    if (!report) return;
    $('#bn-report').hidden = false;
    renderSummary();
    renderComparison();
    renderDaily();
    renderTable();
    renderChart();
  }

  async function load(force = false) {
    if (request || !active()) return;
    clearTimeout(nextUpdate);
    const controller = new AbortController();
    request = controller;
    failure = progress = null;
    renderNotice();
    try {
      const deadline = performance.now() + 370000;
      do {
        const path = '/api/bernini/hourly?poll=1' + (force ? '&refresh=1' : '');
        const data = await api(path,{signal:controller.signal});
        if (controller.signal.aborted) return;
        if (!data.pending) {
          validate(data);
          report = data;
          void loadSample(data.endTime);
          return;
        }
        force = false;
        progress = data;
        renderNotice();
        await new Promise(resolve => setTimeout(resolve,350));
      } while (performance.now() < deadline);
      throw new Error(t('统计超时，请重试。','Request timed out. Please retry.'));
    } catch (error) {
      if (!controller.signal.aborted) failure = error;
    } finally {
      if (request === controller) {
        request = null;
        render();
        // Keep inactive tabs quiet. The server reuses the same snapshot until the next full hour.
        const delay = failure ? 5*60000 : Math.max(60000,Date.parse(report.endTime)+HOUR+5000-Date.now());
        nextUpdate = setTimeout(activate,delay);
      }
    }
  }

  function activate() {
    clearTimeout(nextUpdate);
    if (active() && !document.hidden) {
      void load();
    } else {
      sampling?.controller.abort();
      sampling = null;
      request?.abort();
      request = null;
    }
  }
  $('#bn-refresh').addEventListener('click',() => load(true));
  window.addEventListener('app-language-change',render);
  window.addEventListener('hashchange',activate);
  document.addEventListener('visibilitychange',activate);
  activate();
})();
