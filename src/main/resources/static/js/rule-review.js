'use strict';
(() => {
  function choiceKey(form) {
    return `tidymail-rule-choices:${form.querySelector('[name="account"]').value}:${form.closest('[data-rule-preview]').dataset.draftId}`;
  }

  function effectiveChoices(form, restore = false) {
    const fields = [...form.elements].filter(field => field.matches('[data-conflict-choice]'));
    if (!fields.length) return;
    let saved = {};
    if (restore) {
      try { saved = JSON.parse(sessionStorage.getItem(choiceKey(form)) || '{}'); } catch (_) {}
      for (const select of fields) {
        const value = saved[select.dataset.signature + ':' + select.dataset.sender];
        if ([...select.options].some(option => option.value === value)) select.value = value;
      }
    }
    const remaining = new Set(form.dataset.senders.split(','));
    const choices = {};
    for (const select of fields) {
      if (select.value.startsWith('LEAVE|')) remaining.delete(select.dataset.sender);
      if (select.value) choices[select.dataset.signature + ':' + select.dataset.sender] = select.value;
    }
    try { sessionStorage.setItem(choiceKey(form), JSON.stringify(choices)); } catch (_) {}
    const submit = form.querySelector('[data-conflict-submit]');
    if (submit.dataset.baseDisabled == null) submit.dataset.baseDisabled = String(submit.disabled);
    submit.disabled = submit.dataset.baseDisabled === 'true' || !remaining.size;
    form.querySelector('[data-empty-conflict-draft]').hidden = remaining.size > 0;
    form.querySelector('[data-cancel-conflict]').hidden = remaining.size > 0;
  }
  document.addEventListener('change', event => {
    if (event.target.matches('[data-conflict-choice]')) effectiveChoices(event.target.form);
  });
  function restoreChoices() {
    for (const form of document.querySelectorAll('[data-conflict-form]')) effectiveChoices(form, true);
  }
  document.addEventListener('tidymail:rule-form-loaded', restoreChoices);
  restoreChoices();
  window.addEventListener('pageshow', event => {
    if (event.persisted && document.querySelector('[data-rule-preview]') && !document.getElementById('inboxRule')) location.reload();
  });

  function openExistingRule(link) {
    const preview=link.closest('[data-rule-preview]');
    if (!preview) return;
    const modal=document.createElement('dialog');
    const heading=document.createElement('h2'); heading.textContent=`Open ‘${link.dataset.ruleName}’?`;
    const message=document.createElement('p'); message.textContent='Your draft will be saved. When you return, TidyMail will check for conflicts again.';
    const stay=document.createElement('button'); stay.type='button'; stay.textContent='Keep reviewing'; stay.autofocus=true;
    const open=document.createElement('button'); open.type='button'; open.textContent='Open rule'; open.className='primary';
    const actions=document.createElement('div'); actions.className='row'; actions.append(stay,open);
    modal.setAttribute('aria-label',heading.textContent);
    modal.append(heading,message,actions); document.body.append(modal);
    modal.addEventListener('close', () => { modal.remove(); if (link.isConnected) link.focus(); });
    stay.onclick=()=>modal.close();
    open.onclick=()=>{
      const draft=link.dataset.returnDraft;
      const target=new URL(link.dataset.nativeRule?'/rules/inspect-native':link.href,location.href);
      target.searchParams.set('returnDraft',draft);
      target.searchParams.set('mailScope',preview.dataset.mailScope);
      if(link.dataset.nativeRule)target.searchParams.set('remote',link.dataset.nativeRule);
      modal.close();
      document.dispatchEvent(new CustomEvent('tidymail:open-conflicting-rule',{detail:{link,draft}}));
      location.assign(target);
    };
    modal.showModal();
  }
  async function checkOverlap(button) {
    const root=button.closest('.rule-overlap'), result=root.querySelector('[data-overlap-result]');
    button.disabled=true;result.textContent='Checking Gmail filter conditions…';
    try {
      const body=new URLSearchParams({account:button.dataset.account,preview:button.dataset.preview,remote:button.dataset.remote,fingerprint:button.dataset.fingerprint,inbox:'true'});
      const response=await fetch(`/rules/${button.dataset.ruleId}/interaction-check`,{method:'POST',body,credentials:'same-origin',headers:{'X-Requested-With':'XMLHttpRequest','X-TidyMail-Account':button.dataset.account,[document.querySelector('meta[name=_csrf_header]').content]:document.querySelector('meta[name=_csrf]').content}});
      if(!response.ok){const html=new DOMParser().parseFromString(await response.text(),'text/html');throw new Error(html.querySelector('[role="alert"]')?.textContent||'The filter could not be checked. No match was verified. Try again.');}
      const data=await response.json();if(!root.isConnected)return;
      result.replaceChildren();
      const heading=document.createElement('h4');heading.textContent=data.selectedScope ? `${data.currentInboxMatches} selected emails match both rules` : `${data.currentInboxMatches} current Inbox messages match this filter`;
      const explanation=document.createElement('p');explanation.textContent=data.explanation;
      const coverage=document.createElement('p');coverage.className='muted';coverage.textContent=data.selectedScope ? `Checked ${data.selectionCount} selected emails.` : `Checked ${new Date(data.checkedAt).toLocaleString()}. ${data.unindexedMatches} matching Inbox messages are not currently indexed in TidyMail.`;
      result.append(heading,explanation,coverage);
      const wrap=document.createElement('div');wrap.className='rule-overlap-senders';wrap.tabIndex=0;wrap.setAttribute('role','region');wrap.setAttribute('aria-label','Verified matches by selected sender');
      const table=document.createElement('table'), head=table.createTHead().insertRow();
      for(const text of ['Sender entry',data.selectedScope?'Matching selected emails':'Current Inbox matches indexed here']){const cell=document.createElement('th');cell.textContent=text;head.append(cell);}
      const tbody=table.createTBody();for(const sender of data.senders){const row=tbody.insertRow();row.insertCell().textContent=sender.address;row.insertCell().textContent=String(sender.matches);}
      wrap.append(table);result.append(wrap);
      if(data.examples.length){const title=document.createElement('h4');title.textContent='Examples that match this filter now';result.append(title);for(const e of data.examples){const p=document.createElement('p');p.append(e.sender+' · ');if(e.url){const a=document.createElement('a');a.href=e.url;a.target='_blank';a.rel='noopener noreferrer';a.textContent=e.subject;p.append(a);}else p.append(e.subject);result.append(p);}}
    }catch(error){if(root.isConnected)result.textContent=error.message;}
    finally{button.disabled=false;}
  }
  document.addEventListener('click', async event => {
    const open=event.target.closest('[data-open-conflicting-rule]');
    if(open&&open.closest('[data-rule-preview]')){event.preventDefault();openExistingRule(open);return;}
    const check=event.target.closest('[data-overlap-check]');if(check){if(!check.disabled)await checkOverlap(check);return;}
    const more=event.target.closest('[data-rule-more]');
    if(more){const expanded=more.textContent==='Show less';for(const row of more.closest('[data-rule-preview]').querySelectorAll('[data-rule-extra-example="true"]'))row.hidden=expanded;more.textContent=expanded?'Show more':'Show less';return;}
    const button=event.target.closest('[data-rule-existing]');if(!button||button.disabled)return;
    button.disabled=true;
    const root=button.closest('[data-inbox-rule-result]'), status=root.querySelector('[data-rule-filing-status]');
    try {
      const account=document.body.dataset.account||document.querySelector('form [name="account"]')?.value||root.dataset.account;
      const body=new URLSearchParams({account,mailScope:button.dataset.mailScope});
      if(button.dataset.senders)body.set("senders",button.dataset.senders);
      const response=await fetch(`/rules/${button.dataset.ruleId}/existing-preview`,{method:'POST',body,headers:{'X-Requested-With':'XMLHttpRequest','X-TidyMail-Account':account,[document.querySelector('meta[name=_csrf_header]').content]:document.querySelector('meta[name=_csrf]').content}});
      if(!response.ok){const html=new DOMParser().parseFromString(await response.text(),'text/html');throw new Error(html.querySelector('[role="alert"]')?.textContent||'Could not review existing emails. Try again.');}
      const preview=await response.json();
      if(!root.isConnected || (root.closest('dialog') && !root.closest('dialog').open))return;
      if(document.getElementById('inboxRule'))document.dispatchEvent(new CustomEvent('tidymail:rule-existing-preview',{detail:preview}));
      else {sessionStorage.setItem('tidymail-rule-filing-preview',JSON.stringify({account,preview}));location.assign('/dashboard');}
    } catch(error){status.textContent=error.message;}
    finally{button.disabled=false;}
  });
})();
