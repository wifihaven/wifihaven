import { describe, it, expect, beforeEach, vi } from 'vitest'
import { render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import userEvent from '@testing-library/user-event'
import type { CreateRouterResponse, RouterSummary } from '@/types/api'

vi.mock('@/api/client', () => ({
  api: {
    routers: {
      list: vi.fn(),
      create: vi.fn(),
      delete: vi.fn(),
      update: vi.fn(),
    },
  },
}))

import { api } from '@/api/client'
import { RoutersPage } from './RoutersPage'

const existing: RouterSummary = {
  id: 'r1', name: 'home-gw', enrolled: false,
  lastSeenAt: null, lastEtag: null, createdAt: '2026-05-11T00:00:00Z',
  agentVersion: null,
  dailyLimitsApply: true,
  allowUnassignedDevices: false,
}

const createResp: CreateRouterResponse = {
  routerId: 'r2',
  name: 'new-gw',
  enrollmentToken: 'tok_ABCDEFG_1234567890',
}

// Force the execCommand fallback path — that's what runs in the user's real deploy
// scenario (HTTP on a LAN IP, where navigator.clipboard is undefined and
// window.isSecureContext is false). Stubbing jsdom's real Clipboard instance
// from a test is brittle; testing the fallback path is what matters anyway,
// since it's the one that was silently failing before this fix.
function forceInsecureContext() {
  Object.defineProperty(globalThis, 'isSecureContext', {
    get: () => false, configurable: true,
  })
}

beforeEach(() => {
  vi.resetAllMocks()
  ;(api.routers.list as unknown as ReturnType<typeof vi.fn>).mockResolvedValue([existing])
  ;(api.routers.create as unknown as ReturnType<typeof vi.fn>).mockResolvedValue(createResp)
  forceInsecureContext()
})

async function openTokenDialog() {
  const user = userEvent.setup()
  render(<MemoryRouter><RoutersPage /></MemoryRouter>)
  await screen.findByText('home-gw')
  await user.click(screen.getByRole('button', { name: /enroll router/i }))
  await user.type(screen.getByPlaceholderText('home-gw'), 'new-gw')
  await user.click(screen.getByRole('button', { name: /generate token/i }))
  await screen.findByText(/Save this token now/i)
  return user
}

describe('RoutersPage — copy to clipboard', () => {
  // #2252 — the copy affordance is now a small inline icon on the right of the token field
  // (data-testid="copy-token"), not a full-width button. Its accessible name announces the
  // copy state (idle → "Copy enrollment token to clipboard", success → "…copied", fail →
  // "Copy failed"), so a screen reader hears the feedback the icon shows visually.
  it('copies the enrollment token via execCommand fallback on HTTP/LAN deploys', async () => {
    const execCommand = vi.fn().mockReturnValue(true)
    Object.defineProperty(document, 'execCommand', {
      value: execCommand, configurable: true, writable: true,
    })

    const user = await openTokenDialog()
    const copyIcon = screen.getByTestId('copy-token')
    expect(copyIcon).toHaveAccessibleName(/copy enrollment token/i)
    await user.click(copyIcon)

    expect(execCommand).toHaveBeenCalledWith('copy')
    await waitFor(() => {
      expect(screen.getByTestId('copy-token')).toHaveAccessibleName(/copied/i)
    })
  })

  it('shows a failure message when the copy fails so the user can fall back to manual select', async () => {
    Object.defineProperty(document, 'execCommand', {
      value: vi.fn().mockReturnValue(false),
      configurable: true, writable: true,
    })

    const user = await openTokenDialog()
    await user.click(screen.getByTestId('copy-token'))

    await waitFor(() => {
      expect(screen.getByTestId('copy-token')).toHaveAccessibleName(/copy failed/i)
    })
    // The inline alert gives the manual-copy fallback instruction.
    expect(screen.getByRole('alert')).toHaveTextContent(/select the token above/i)
  })

  it('is a keyboard-activatable button (accessible inline affordance)', async () => {
    const execCommand = vi.fn().mockReturnValue(true)
    Object.defineProperty(document, 'execCommand', {
      value: execCommand, configurable: true, writable: true,
    })

    await openTokenDialog()
    const copyIcon = screen.getByTestId('copy-token')
    expect(copyIcon.tagName).toBe('BUTTON')
    copyIcon.focus()
    expect(copyIcon).toHaveFocus()
  })

  it('renders the token in a selectable readonly input as a manual-copy fallback', async () => {
    await openTokenDialog()
    const input = screen.getByDisplayValue(createResp.enrollmentToken) as HTMLInputElement
    expect(input.tagName).toBe('INPUT')
    expect(input.readOnly).toBe(true)
  })
})

describe('RoutersPage — #771 agent version', () => {
  it('renders the reported agent version as a v-prefixed chip when present', async () => {
    const withVersion: RouterSummary = {
      ...existing, id: 'r3', name: 'gw-with-ver', agentVersion: '0.2.1',
    }
    ;(api.routers.list as unknown as ReturnType<typeof vi.fn>).mockResolvedValue([withVersion])
    render(<MemoryRouter><RoutersPage /></MemoryRouter>)
    const chip = await screen.findByTestId('router-agent-version')
    expect(chip).toHaveTextContent('v0.2.1')
  })

  it('omits the version chip when agentVersion is null (legacy router)', async () => {
    render(<MemoryRouter><RoutersPage /></MemoryRouter>)
    await screen.findByText('home-gw')
    expect(screen.queryByTestId('router-agent-version')).toBeNull()
  })
})

describe('RoutersPage — #3050 daily time limits per router', () => {
  it('shows the switch on, and turning it off PATCHes the router and reflects the result', async () => {
    (api.routers.update as unknown as ReturnType<typeof vi.fn>).mockResolvedValue({
      ...existing, dailyLimitsApply: false,
    })
    const user = userEvent.setup()
    render(<MemoryRouter><RoutersPage /></MemoryRouter>)
    const box = (await screen.findByTestId('router-daily-limits')) as HTMLInputElement
    expect(box.checked).toBe(true)
    await user.click(box)
    expect(api.routers.update).toHaveBeenCalledWith('r1', { dailyLimitsApply: false })
    await waitFor(() => {
      expect((screen.getByTestId('router-daily-limits') as HTMLInputElement).checked).toBe(false)
    })
  })
})

describe('RoutersPage — #3062 rename a router', () => {
  it('renames a router inline: Rename, type, Save PATCHes the trimmed name and shows it', async () => {
    (api.routers.update as unknown as ReturnType<typeof vi.fn>).mockResolvedValue({
      ...existing, name: 'Home',
    })
    const user = userEvent.setup()
    render(<MemoryRouter><RoutersPage /></MemoryRouter>)
    await screen.findByText('home-gw')
    await user.click(screen.getByRole('button', { name: /rename home-gw/i }))
    const input = screen.getByTestId('router-rename-input') as HTMLInputElement
    expect(input.value).toBe('home-gw')
    await user.clear(input)
    await user.type(input, '  Home  ')
    await user.click(screen.getByRole('button', { name: /^save$/i }))
    expect(api.routers.update).toHaveBeenCalledWith('r1', { name: 'Home' })
    expect(await screen.findByText('Home')).toBeInTheDocument()
    expect(screen.queryByTestId('router-rename-input')).toBeNull()
  })

  it('Enter saves and Escape cancels without a request', async () => {
    (api.routers.update as unknown as ReturnType<typeof vi.fn>).mockResolvedValue({
      ...existing, name: 'Ski house',
    })
    const user = userEvent.setup()
    render(<MemoryRouter><RoutersPage /></MemoryRouter>)
    await screen.findByText('home-gw')

    await user.click(screen.getByRole('button', { name: /rename home-gw/i }))
    await user.type(screen.getByTestId('router-rename-input'), ' x{Escape}')
    expect(screen.queryByTestId('router-rename-input')).toBeNull()
    expect(api.routers.update).not.toHaveBeenCalled()
    expect(screen.getByText('home-gw')).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: /rename home-gw/i }))
    const input = screen.getByTestId('router-rename-input')
    await user.clear(input)
    await user.type(input, 'Ski house{Enter}')
    expect(api.routers.update).toHaveBeenCalledWith('r1', { name: 'Ski house' })
    expect(await screen.findByText('Ski house')).toBeInTheDocument()
  })

  it('does not send a blank name, and keeps the editor open with an error', async () => {
    const user = userEvent.setup()
    render(<MemoryRouter><RoutersPage /></MemoryRouter>)
    await screen.findByText('home-gw')
    await user.click(screen.getByRole('button', { name: /rename home-gw/i }))
    await user.clear(screen.getByTestId('router-rename-input'))
    await user.click(screen.getByRole('button', { name: /^save$/i }))
    expect(api.routers.update).not.toHaveBeenCalled()
    expect(screen.getByTestId('router-rename-input')).toBeInTheDocument()
    expect(screen.getByText(/name is required/i)).toBeInTheDocument()
  })
})

describe('RoutersPage — #3064 devices with no profile per router', () => {
  it('shows the switch off, and turning it on PATCHes the router and reflects the result', async () => {
    (api.routers.update as unknown as ReturnType<typeof vi.fn>).mockResolvedValue({
      ...existing, allowUnassignedDevices: true,
    })
    const user = userEvent.setup()
    render(<MemoryRouter><RoutersPage /></MemoryRouter>)
    const box = (await screen.findByTestId('router-allow-unassigned')) as HTMLInputElement
    expect(box.checked).toBe(false)
    await user.click(box)
    expect(api.routers.update).toHaveBeenCalledWith('r1', { allowUnassignedDevices: true })
    await waitFor(() => {
      expect((screen.getByTestId('router-allow-unassigned') as HTMLInputElement).checked).toBe(true)
    })
  })
})

describe('RoutersPage — #2235 deep link to the enroll dialog', () => {
  // The install script (openwrt/install.sh) links straight to ${BLOCK_PAGE_URL}/routers?add=1
  // so the operator lands on the open "Enroll a Router" dialog with no extra clicks.
  it('auto-opens the enroll dialog when ?add=1 is in the URL', async () => {
    render(<MemoryRouter initialEntries={['/routers?add=1']}><RoutersPage /></MemoryRouter>)
    // The modal title appears without any click.
    expect(await screen.findByText(/Enroll a Router/i)).toBeInTheDocument()
    expect(screen.getByPlaceholderText('home-gw')).toBeInTheDocument()
  })

  it('does not open the dialog on a plain /routers visit', async () => {
    render(<MemoryRouter initialEntries={['/routers']}><RoutersPage /></MemoryRouter>)
    await screen.findByText('home-gw')
    expect(screen.queryByText(/Enroll a Router/i)).not.toBeInTheDocument()
  })
})

describe('RoutersPage — enroll form', () => {
  it('(#568) submits the form when Enter is pressed in the name field', async () => {
    const user = userEvent.setup()
    render(<MemoryRouter><RoutersPage /></MemoryRouter>)
    await screen.findByText('home-gw')
    await user.click(screen.getByRole('button', { name: /enroll router/i }))

    const nameInput = screen.getByPlaceholderText('home-gw') as HTMLInputElement
    await user.type(nameInput, 'new-gw{Enter}')

    await waitFor(() =>
      expect(api.routers.create).toHaveBeenCalledWith({ name: 'new-gw' }),
    )
  })
})

