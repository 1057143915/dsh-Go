import assert from 'node:assert/strict';
import { test } from 'node:test';
import { cleanGeminiHistory } from '../bridge/dsh-go-bridge/lib/agents/hub.js';

test('cleanGeminiHistory strips session_context wrapper and Thought markers and drops Function Response bubbles', () => {
  const events = [
    { type: 'turn.start', turn: 1 },
    { type: 'user.message', text: '<session_context>\n目录/文件tree\n</session_context>\n你好', blocks: [{ type: 'text', text: '<session_context>\n目录/文件tree\n</session_context>\n你好' }] },
    { type: 'assistant.message', blocks: [{ type: 'text', text: '[Thought: true][Thought: true]你好!有什么我可以帮你的吗?' }] },
    { type: 'user.message', text: '[Function Response: google_web_search]\n{"result":"..."}', blocks: [{ type: 'text', text: '[Function Response: google_web_search]' }] },
    { type: 'user.message', text: '北京天气', blocks: [{ type: 'text', text: '北京天气' }] },
  ];
  const cleaned = cleanGeminiHistory(events);
  const users = cleaned.filter(e => e.type === 'user.message');
  assert.deepEqual(users.map(u => u.text), ['你好', '北京天气']);
  assert.equal(users[0].blocks[0].text, '你好');
  const asst = cleaned.find(e => e.type === 'assistant.message');
  assert.equal(asst.blocks[0].text, '你好!有什么我可以帮你的吗?');
});
