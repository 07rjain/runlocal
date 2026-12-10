(() => {
  const demo = document.querySelector('.phone-demo');
  if (!demo) return;

  const composer = demo.querySelector('.phone-composer');
  const prompt = demo.querySelector('#demo-prompt');
  const conversation = demo.querySelector('.phone-conversation');
  const message = demo.querySelector('#demo-message');
  const modelName = demo.querySelector('#demo-model-name');
  const navigation = demo.querySelector('.phone-tabs');
  const views = Array.from(navigation.querySelectorAll('button'), button => ({
    button,
    panel: demo.querySelector('#' + button.getAttribute('aria-controls')),
  }));
  const modelButtons = demo.querySelectorAll('.phone-models button');

  function showView(activeId) {
    for (const { button, panel } of views) {
      const active = panel.id === activeId;
      panel.hidden = !active;
      button.setAttribute('aria-pressed', String(active));
    }
  }

  for (const { button, panel } of views) {
    button.addEventListener('click', () => showView(panel.id));
  }

  for (const button of modelButtons) {
    button.addEventListener('click', () => {
      for (const model of modelButtons) {
        model.setAttribute('aria-pressed', String(model === button));
      }
      modelName.textContent = button.querySelector('strong').textContent;
      showView('demo-chat');
      prompt.focus({ preventScroll: true });
    });
  }

  composer.addEventListener('submit', event => {
    event.preventDefault();
    const text = prompt.value.trim();
    if (!text) return;

    message.textContent = text;
    prompt.value = '';
    conversation.scrollTop = conversation.scrollHeight;
  });

  prompt.addEventListener('keydown', event => {
    if (event.key !== 'Enter' || event.shiftKey || event.isComposing || event.keyCode === 229) return;
    event.preventDefault();
    composer.requestSubmit();
  });

  navigation.hidden = false;
  composer.hidden = false;
})();
